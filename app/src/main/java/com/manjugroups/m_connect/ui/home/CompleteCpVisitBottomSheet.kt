package com.manjugroups.m_connect.ui.home

import com.manjugroups.m_connect.ui.common.ButtonLoader
import com.manjugroups.m_connect.ui.common.toastSafe

import android.Manifest
import android.util.Log
import android.app.Dialog
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.manjugroups.m_connect.ui.common.AppToast as Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.res.ResourcesCompat
import androidx.core.os.bundleOf
import coil.load
import androidx.fragment.app.setFragmentResult
import androidx.fragment.app.setFragmentResultListener
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.util.EditableTimeFormat
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.BookingExchangeSource
import com.manjugroups.m_connect.network.BookingVisitSource
import com.manjugroups.m_connect.network.CancelCpVisitRequest
import com.manjugroups.m_connect.util.ongoingOnly
import com.manjugroups.m_connect.network.BookingPlotPrefillResponse
import com.manjugroups.m_connect.network.ClientProfile
import com.manjugroups.m_connect.network.ConvertCpVisitToSiteVisitRequest
import com.manjugroups.m_connect.network.CpVisitDetail
import com.manjugroups.m_connect.network.CreateBookingRequest
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.InventoryUnit
import com.manjugroups.m_connect.network.LoanBank
import com.manjugroups.m_connect.network.MarkClientMetRequest
import com.manjugroups.m_connect.network.MarketingProject
import com.manjugroups.m_connect.ui.hr.CalendarRangePickerSheet
import com.manjugroups.m_connect.network.ProposedSiteVisit
import com.manjugroups.m_connect.network.RecordCpReferralRequest
import com.manjugroups.m_connect.network.SetOutcomeRequest
import com.manjugroups.m_connect.network.StorageUploader
import com.manjugroups.m_connect.network.ManualProfilePatch
import com.manjugroups.m_connect.network.SetSiteVisitOutcomeRequest
import com.manjugroups.m_connect.network.SvNotInterestedDetail
import com.manjugroups.m_connect.network.UpdateTelecallerLeadRequest
import com.manjugroups.m_connect.network.SiteVisitAttendeeRequest
import com.manjugroups.m_connect.network.StaffData
import com.manjugroups.m_connect.ui.common.SearchableOption
import com.manjugroups.m_connect.ui.common.SearchableSelectionDialog
import com.manjugroups.m_connect.ui.common.BookingUploadFieldView
import com.manjugroups.m_connect.ui.common.bookingMobileNumber
import com.manjugroups.m_connect.ui.common.preferredCpClientName
import com.manjugroups.m_connect.ui.common.preferredCpClientPhone
import com.manjugroups.m_connect.ui.marketing.bookings.BookingCalc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import com.manjugroups.m_connect.ui.common.showOnce
import com.manjugroups.m_connect.ui.marketing.cpTypeSupportsOtherOutcome
import com.manjugroups.m_connect.ui.marketing.isNewClientCpType
import com.manjugroups.m_connect.ui.marketing.shouldOfferOtherOutcome

/**
 * Outcome Information bottom sheet — full Booking flow (7 sub-tabs).
 *
 * State machine:
 *   - Top tab (Outcome): BOOKING · SITE_VISIT · POSTPONE · NOT_INTERESTED
 *   - Booking sub-tab (BookingSub): CLIENT · PROFESSIONAL · OFFICE · BOOKING
 *                                   · CHARGES · PAYMENT · STAFF
 *   - Within CLIENT sub-tab: BookingStep FIND_MOBILE → CLIENT_FORM
 *
 * Submit (Save Booking) collects every captured field across all sub-tabs
 * and writes them to the visit's setOutcome.notes payload (single string
 * the backend already accepts), with outcome="converted_to_booking". When
 * a dedicated booking-create endpoint lands, persistBooking() flips to it.
 */
class CompleteCpVisitBottomSheet : BottomSheetDialogFragment() {

    private val geoApi = GeoTrackApi.create()
    private val api = ApiService.create()
    private lateinit var session: SessionManager
    private val referralRequestId: String by lazy { java.util.UUID.randomUUID().toString() }

    /**
     * Booking-form auto-save. Pushes the serialised form state to a
     * Convex draft row + a local SharedPreferences mirror on a
     * debounced timer (2s). Restores on dialog open so an app
     * crash, kill-from-recent-apps, or login from another phone all
     * resume the operator's typing instead of throwing it away.
     * See BookingDraftManager.kt for the persistence details.
     */
    private var draftManager: BookingDraftManager? = null
    private var draftRestoreApplied: Boolean = false
    private var draftSuppressSave: Boolean = false
    private var isUpdatingFields: Boolean = false

    // ---- Enums ----------------------------------------------------------
    private enum class Outcome { BOOKING, SITE_VISIT, POSTPONE, NOT_INTERESTED }
    private enum class BookingSub {
        CLIENT, PROFESSIONAL, OFFICE, BOOKING, CHARGES, PAYMENT, STAFF
    }
    private enum class BookingStep { FIND_MOBILE, CLIENT_FORM }
    private enum class YesNo { YES, NO }
    private enum class SaveAs { DRAFT, CONFIRMED }

    private var activeOutcome: Outcome = Outcome.BOOKING
    // #80: for the normal CP flow the user must FIRST pick an outcome type
    // (Booking / Site visit / Postpone / Not Interested) before any form opens —
    // the Booking form no longer opens by default. Forced modes (SV-cum-CP lock,
    // standalone booking, site-visit outcome, or a caller-provided outcome arg)
    // set this true so they skip the chooser.
    private var outcomeChosen: Boolean = false
    private var outcomeInteractionStarted: Boolean = false
    // Synchronous signal from Trip Details that this is an SV-cum-CP. It lets
    // the first chooser paint the locked decision set while the detail request
    // preloads the Site Visit form in the background.
    private var svFixedHint: Boolean = false
    // True when a caller-supplied STANDARD outcome arg (booking / site_visit /
    // postpone / not_interested) pre-selected the form and skipped the chooser.
    // detectAndApplyLockedSvMode uses this to reopen the "What happened with
    // the client?" chooser when the visit is still PENDING — a stray/leaked
    // outcome must not silently drop a fresh completion into a form.
    private var outcomeArgPreselected: Boolean = false
    private var otherRemarksShown: Boolean = false
    private var otherOutcomeSaving: Boolean = false
    private var referralCaptureShown: Boolean = false
    private data class PendingReferral(
        val name: String,
        val phone: String,
        val address: String,
    )
    private var referralDecisionTaken: Boolean = false
    private var pendingReferral: PendingReferral? = null
    private var referralContinuation: (() -> Unit)? = null
    private var cancelReasonShown: Boolean = false
    // The reusable centre outcome-picker (shown when a type still needs choosing).
    private var outcomePickerDialog: android.app.Dialog? = null
    // The Material bottom-sheet container view (design_bottom_sheet). Hidden
    // (alpha 0) while the picker floats over the screen so the sheet + picker
    // never show at once; revealed once an outcome is chosen.
    private var sheetContainerView: View? = null
    private var bookingSub: BookingSub = BookingSub.CLIENT
    private var bookingStep: BookingStep = BookingStep.FIND_MOBILE
    /**
     * The deepest sub-tab the user has progressed THROUGH via the
     * Next button. Sub-tap navigation is gated on this — the user can
     * tap a previously-visited tab to jump back and edit, but cannot
     * tap a tab ahead of where they've validated up to. Forward
     * navigation must still go through Next so the per-step
     * validation runs (required fields, etc.).
     */
    private var maxVisitedBookingSub: BookingSub = BookingSub.CLIENT

    // Form state for radio/checkbox rows
    private var bookIsAgainstVisit: YesNo = YesNo.YES
    private var bookDuplicate: Boolean = true
    private var payGstApplicable: Boolean = true
    private var payOtherApplicable: Boolean = true
    // Balance Payment Schedule plan — "Regular" (30d) / "Flexi" (60d) /
    // "Special" (180d, only when the project enables it). Flexi keeps
    // mapping to the legacy freePayment flag on the wire.
    private var payPlan: String = "Regular"
    // specialPaymentEnabled from the latest plot-prefill; either this or the
    // selected project row unlocks the Special plan option.
    private var plotPrefillSpecialPayment: Boolean = false
    private var plotScheduleMaxDays: Int = 0
    // specialPaymentEnabled resolved from /api/projects/get — that route
    // passes the RAW project doc through on every deployed backend, unlike
    // the trimmed marketing-projects / plot-prefill responses which only
    // carry the flag on newer deploys.
    private var projectDetailSpecialPayment: Boolean = false

    // Client Image (web parity: optional client photo on Client Details).
    // The storage id rides the create payload; server stores it on the
    // clients master row.
    private var clientImageStorageId: String? = null
    private var clientImageFileName: String? = null
    private var clientImageLocalUri: Uri? = null
    private var imgClientPhoto: ImageView? = null
    private var tvClientImageName: TextView? = null
    private var btnClientImageAction: TextView? = null
    private var cardClientImageUpload: View? = null
    private var tvClientImageAction: TextView? = null
    private var rowClientImagePreview: View? = null

    private val clientImageCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) showClientImageCamera()
            else Toast.makeText(
                requireContext(), "Camera permission is needed to take a photo", Toast.LENGTH_SHORT,
            ).show()
        }

    private val pickClientImage =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) uploadClientImage(uri)
        }

    /** MMS-279: Not Booking remarks box waiting for voice typing (reason key). */
    private var speechTargetReason: String? = null

    /** The phone's voice typing (Google): the spoken text fills the remarks box. */
    private val speechToText =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val target = speechTargetReason
            speechTargetReason = null
            if (result.resultCode != android.app.Activity.RESULT_OK || target == null) return@registerForActivityResult
            val spoken = result.data
                ?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrEmpty()) svFollowUpForm?.appendSpokenText(target, spoken)
        }

    // ── Not Booking remarks "Record" with Airix (MMS-279) ─────────────────
    // Tamil / Tanglish / English: the mic streams to a short Airix live
    // session and the text fills the remarks box as the staff talks. When
    // Airix isn't available the phone's voice typing (English) is used.

    private var dictation: com.manjugroups.m_connect.audio.LiveDictation? = null
    private var dictationReason: String? = null
    private var dictationMicPendingReason: String? = null
    private var dictationStarting = false

    private val dictationMicPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val reason = dictationMicPendingReason
            dictationMicPendingReason = null
            if (reason == null) return@registerForActivityResult
            if (granted) startDictation(reason)
            else toastSafe("Allow the microphone to record the remarks, or type them.", Toast.LENGTH_LONG)
        }

    private fun onRecordRemarksTapped(reasonKey: String) {
        if (dictationReason == reasonKey && dictation != null) {
            stopDictation()
            return
        }
        if (dictation != null || dictationStarting) return
        val ctx = context ?: return
        if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            dictationMicPendingReason = reasonKey
            dictationMicPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        startDictation(reasonKey)
    }

    private fun startDictation(reasonKey: String) {
        val svId = argSiteVisitId
        val form = svFollowUpForm ?: return
        if (svId == null) {
            startVoiceTyping(reasonKey)
            return
        }
        dictationStarting = true
        form.setRecordState(reasonKey, SvFollowUpForm.RecordState.CONNECTING)
        viewLifecycleOwner.lifecycleScope.launch {
            val answer = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                runCatching {
                    geoApi.createSiteVisitDictationSession(
                        session.bearerToken,
                        com.manjugroups.m_connect.network.SiteVisitIdRequest(svId),
                    )
                }.getOrNull()
            }
            dictationStarting = false
            if (!isAdded) return@launch
            val wsUrl = answer?.wsUrl?.takeIf { answer.success && answer.enabled == true && it.isNotBlank() }
            if (wsUrl == null) {
                form.setRecordState(reasonKey, SvFollowUpForm.RecordState.IDLE)
                toastSafe("Airix isn't available right now. Using the phone's voice typing (English).", Toast.LENGTH_LONG)
                startVoiceTyping(reasonKey)
                return@launch
            }
            form.beginLiveText(reasonKey)
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val live = com.manjugroups.m_connect.audio.LiveDictation.open(
                wsUrl,
                onText = { text -> main.post { if (isAdded) svFollowUpForm?.showLiveText(reasonKey, text) } },
                onFinished = { error ->
                    main.post {
                        if (dictationReason == reasonKey) {
                            dictation = null
                            dictationReason = null
                        }
                        if (!isAdded) return@post
                        svFollowUpForm?.setRecordState(reasonKey, SvFollowUpForm.RecordState.IDLE)
                        if (error != null) toastSafe(error, Toast.LENGTH_LONG)
                    }
                },
            )
            dictation = live
            dictationReason = reasonKey
            if (live.start()) form.setRecordState(reasonKey, SvFollowUpForm.RecordState.LISTENING)
        }
    }

    override fun onDestroyView() {
        // The sheet closed while recording: stop the mic and the session now.
        dictation?.cancel()
        dictation = null
        dictationReason = null
        super.onDestroyView()
    }

    private fun stopDictation() {
        val reason = dictationReason ?: return
        svFollowUpForm?.setRecordState(reason, SvFollowUpForm.RecordState.FINISHING)
        dictation?.stop()
    }

    private fun startVoiceTyping(reasonKey: String) {
        val intent = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Speak the remarks")
        }
        speechTargetReason = reasonKey
        try {
            speechToText.launch(intent)
        } catch (e: android.content.ActivityNotFoundException) {
            speechTargetReason = null
            toastSafe("Voice typing isn't available on this phone. Please type the remarks.", Toast.LENGTH_LONG)
        }
    }
    private enum class BookingDocumentKind {
        ADVANCE_PROOF, AADHAAR, AADHAAR_BACK, PAN, CEF_FRONT, CEF_BACK
    }
    private var pendingBookingDocumentKind: BookingDocumentKind? = null
    private var advanceProofStorageId: String? = null
    private var advanceProofFileName: String? = null
    private var aadhaarDocumentStorageId: String? = null
    private var aadhaarDocumentFileName: String? = null
    private var aadhaarBackDocumentStorageId: String? = null
    private var aadhaarBackDocumentFileName: String? = null
    private var panDocumentStorageId: String? = null
    private var panDocumentFileName: String? = null
    private var cefFormFrontDocumentStorageId: String? = null
    private var cefFormFrontDocumentFileName: String? = null
    private var cefFormBackDocumentStorageId: String? = null
    private var cefFormBackDocumentFileName: String? = null
    private val pickBookingDocument =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val kind = pendingBookingDocumentKind
            pendingBookingDocumentKind = null
            if (uri != null && kind != null) uploadBookingDocument(uri, kind)
        }
    private var staffSaveAs: SaveAs = SaveAs.DRAFT
    private var lastBookingPrefillKey: String? = null
    private var bookingGstPercent: Double? = null

    // ---- Top tab views --------------------------------------------------
    private data class OutcomeTab(
        val cell: View?,
        val circle: View?,
        val label: TextView?,
        val indicator: View?,
    )
    private var tabBooking = OutcomeTab(null, null, null, null)
    private var tabSiteVisit = OutcomeTab(null, null, null, null)
    private var tabPostpone = OutcomeTab(null, null, null, null)
    private var tabNotInterested = OutcomeTab(null, null, null, null)

    // SV-via-CP locked mode. When the CP visit carries proposedSiteVisit,
    // the sheet locks to Site Visit only, fades + disables every other
    // tab, renders form fields read-only, and swaps Save for a Reject /
    // Confirm pair.
    private var lockedFromProposedSv: Boolean = false
    private var cpLockedFooter: View? = null
    private var btnCpLockedReject: TextView? = null
    private var btnCpLockedConfirm: TextView? = null
    private var btnCpLockedCancel: TextView? = null

    // Cached CP visit detail captured when the locked-SV mode is engaged.
    // The Confirm button path uses `convertedSiteVisitId` to decide whether
    // the SV already exists (telecaller pre-created it via
    // siteVisits.create with clientPlaceVisitId — call setOutcome to flip
    // the existing pending SV to confirmed) or still needs to be
    // materialized from the proposed payload (call convertToSiteVisit).
    // Without this distinction the old Confirm path was hitting
    // convertCpVisitToSiteVisit unconditionally, and that mutation
    // short-circuits when convertedSiteVisitId is already set — so the
    // linked SV's confirmationStatus stayed "pending" and the row never
    // left the Fixed tab on the web's /marketing/site-visits page.
    private var lockedCpVisit: CpVisitDetail? = null

    /**
     * Jointness as reported by the loaded visit, which is authoritative.
     *
     * The `cpType` argument alone was not enough: a Joint CP created through
     * a category path (booking / SV-cum-CP / new client) can carry that
     * category in `cpType` while its joint nature lives in `joint` and
     * `jointCpCategory`. When that happened the sheet treated the visit as an
     * ordinary CP, skipped the Joint CP carve-out in
     * [cpOutcomeConfirmationError], and demanded a terminal parent status the
     * parent is not supposed to reach yet - surfacing "The outcome was
     * received, but the CP status was not finalized" on a save that had in
     * fact succeeded.
     */
    private var detailSaysJointCp: Boolean = false
    // cpType / jointCpCategory from the loaded visit. A Joint CP arrives with
    // cpType "joint_cp"; its real purpose (booking / collection) is the
    // joint category, which decides the follow-up date cap.
    private var detailCpType: String? = null
    private var detailJointCpCategory: String? = null
    // CP-assigned staff (the on-site person) from the loaded CP visit. An SV
    // fixed from this CP defaults its Site Incharge to this staffer — so the
    // QR scan shows the on-site incharge, NOT the telecaller who fixed it.
    private var cpAssignedStaff: com.manjugroups.m_connect.network.CpVisitStaff? = null

    /**
     * "Pure SV" outcome mode. When [ARG_SITE_VISIT_ID] is set the sheet
     * is being invoked from the Trip Details screen of a real siteVisits
     * row (not a CP visit). In this mode:
     *   - The Site Visit top tab is disabled and faded (this row IS
     *     already an SV — re-converting would be nonsensical).
     *   - Booking / Postpone / Not Interested all persist via the
     *     /api/marketing/siteVisits/... endpoints instead of the CP
     *     path.
     *   - markClientMet is skipped (no CP visit to mark).
     */
    private val isSiteVisitMode: Boolean
        get() {
            val raw = arguments?.getString(ARG_SITE_VISIT_ID)
            return !raw.isNullOrBlank()
        }

    private val argSiteVisitId: String?
        get() = arguments?.getString(ARG_SITE_VISIT_ID)?.takeIf { it.isNotBlank() }

    private val siteVisitLockedOutcome: Outcome?
        get() = arguments?.getString(ARG_SITE_VISIT_LOCKED_OUTCOME)
            ?.takeIf { it.isNotBlank() }
            ?.let(::outcomeFromArg)

    /**
     * Standalone booking mode. Set when the sheet is opened from the
     * Bookings list (+ button) — no CP visit and no SV row behind it.
     * In this mode:
     *   - Site Visit / Postpone / Not Interested top tabs are faded
     *     and unclickable (only Booking makes sense without a visit
     *     to attach an outcome to).
     *   - persistBooking POSTs directly to /api/bookings via
     *     api.createBooking instead of the CP setOutcome path.
     */
    private val isStandaloneBookingMode: Boolean
        get() = arguments?.getBoolean(ARG_STANDALONE_BOOKING, false) == true

    private val cpType: String?
        get() = arguments?.getString(ARG_CP_TYPE)
    private val isJointCp: Boolean
        get() = jointCtaMode != null ||
            detailSaysJointCp ||
            isJointCpTypeValue(cpType)
    private val jointCtaMode: String?
        get() = arguments?.getString(ARG_JOINT_CTA_MODE)
    private val jointOutcomeSummary: String?
        get() = arguments?.getString(ARG_JOINT_OUTCOME_SUMMARY)?.takeIf { it.isNotBlank() }

    /**
     * Cached display name for the visit's lead/client, set when the
     * locked SV mode initialises. Used by [renderVisitorRows] so the
     * first visitor card auto-fills with the lead's name + Relation =
     * Self — the common 1-visitor case where the only attendee is
     * the client themself. Field staff can still edit the row.
     */
    private var cachedLeadDisplayName: String? = null
    // The CP's known client contact (from the loaded visit detail). When set,
    // choosing the Booking outcome skips the "enter mobile number" step and
    // opens the client form pre-filled. Null on a manual CP with no contact.
    private var cpClientPhone: String? = null
    private var cpClientName: String? = null

    /**
     * Cached lead-side attendees array (if the telecaller pre-set any
     * via the SV-fix payload). Replays into the visitor cards
     * one-for-one when [renderVisitorRows] runs.
     */
    private var cachedPrefilledAttendees: List<com.manjugroups.m_connect.network.CpVisitAttendee>? = null

    // ---- Sub-tab views --------------------------------------------------
    private var subTabsScroll: HorizontalScrollView? = null
    private var subTabClient: TextView? = null
    private var subTabProfessional: TextView? = null
    private var subTabOffice: TextView? = null
    private var subTabBooking: TextView? = null
    private var subTabCharges: TextView? = null
    private var subTabPayment: TextView? = null
    private var subTabStaff: TextView? = null

    // ---- Body view roots ------------------------------------------------
    private var bodyComingSoon: View? = null
    private var bodyFindClient: View? = null
    private var bodyClientForm: View? = null
    private var bodyProfessional: View? = null
    private var bodyOffice: View? = null
    private var bodyBooking: View? = null
    private var bodyCharges: View? = null
    private var bodyPayment: View? = null
    private var bodyStaff: View? = null

    // ---- Field refs (lots — keep them grouped) -------------------------
    // Client form (Frame 3) — many already declared.
    private var etClientMobile: EditText? = null
    private var tvFormPhone: TextView? = null
    private var formSameAsPersonalChecked: Boolean = false
    private var tvFormTitle: TextView? = null
    private var etFormName: EditText? = null
    private var etFormFather: EditText? = null
    private var tvFormDob: TextView? = null
    private var tvFormAnniversary: TextView? = null
    private var etFormAltNumber: EditText? = null
    private var etFormWhatsApp: EditText? = null
    private var etFormEmail: EditText? = null
    private var tvFormNationality: TextView? = null
    private var etFormHomeAddress: EditText? = null
    private var etFormHomeDoorNo: EditText? = null
    private var etFormHomeStreet: EditText? = null
    private var etFormHomeAddressLine2: EditText? = null
    private var etFormPincode: EditText? = null
    private var etFormState: EditText? = null
    private var etFormDistrict: EditText? = null
    private var etFormLocation: EditText? = null
    private var etFormLocationMap: EditText? = null

    // Professional
    private var tvProfProfession: TextView? = null
    private var tvProfDepartment: TextView? = null
    private var groupProfDepartment: View? = null
    private var groupProfOtherDepartment: View? = null
    private var etProfOtherDepartment: EditText? = null
    private var etProfDesignation: EditText? = null
    private var etProfIncome: EditText? = null

    // Office
    private var etOfficeName: EditText? = null
    private var etOfficeEmail: EditText? = null
    private var etOfficeMobile: EditText? = null
    private var etOfficePhone: EditText? = null
    private var etOfficeAddress: EditText? = null
    private var etOfficeDoorNo: EditText? = null
    private var etOfficeStreet: EditText? = null
    private var etOfficeAddressLine2: EditText? = null
    private var etOfficeArea: EditText? = null
    private var etOfficePincode: EditText? = null

    // Booking
    private var tvBookType: TextView? = null
    private var bookConversionManualEntry: Boolean = false
    private var bookExchangeManualEntry: Boolean = true
    private var groupBookConversion: View? = null
    private var groupBookConversionManual: View? = null
    private var groupBookConversionLinked: View? = null
    private var tvBookConversionSource: TextView? = null
    private var etBookConversionProject: EditText? = null
    private var etBookConversionPlot: EditText? = null
    private var etBookConversionCredit: EditText? = null
    private var etBookConversionNotes: EditText? = null
    private var groupBookConversionNotes: View? = null
    private var etBookConversionSourceBooking: EditText? = null
    private var groupBookExchange: View? = null
    private var groupBookExchangeManual: View? = null
    private var groupBookExchangeLinkedInternal: View? = null
    private var groupBookExchangeLinked: View? = null
    private var tvBookExchangeSource: TextView? = null
    private var etBookExchangeProject: EditText? = null
    private var etBookExchangePlot: EditText? = null
    private var etBookExchangeExtent: EditText? = null
    private var tvBookExchangeInternalProject: TextView? = null
    private var tvBookExchangeInternalPlot: TextView? = null
    private var tvBookExchangeInternalStatus: TextView? = null
    private var etBookExchangeLookupProject: EditText? = null
    private var etBookExchangeLookupPlot: EditText? = null
    private var etBookExchangeMobile: EditText? = null
    private var etBookExchangeSourceBooking: EditText? = null
    private var tvBookExchangeLinkedProperty: TextView? = null
    private var cardBookExchangeSummary: View? = null
    private var tvBookSummaryLabel1: TextView? = null
    private var tvBookSummaryValue1: TextView? = null
    private var tvBookSummaryLabel2: TextView? = null
    private var tvBookSummaryValue2: TextView? = null
    private var tvBookSummaryLabel3: TextView? = null
    private var tvBookSummaryValue3: TextView? = null
    private var tvBookSummaryLabel4: TextView? = null
    private var tvBookSummaryValue4: TextView? = null
    private var groupBookExchangeValue: View? = null
    private var exchangeSourceCandidates: List<BookingExchangeSource> = emptyList()
    private var internalExchangeCandidates: List<BookingExchangeSource> = emptyList()
    private var selectedExchangeCandidate: BookingExchangeSource? = null
    private var lblBookExchangeValue: TextView? = null
    private var etBookExchangeValue: EditText? = null
    private var tvBookExchangeBalance: TextView? = null
    private var etBookExchangeNotes: EditText? = null
    private var tvBookSource: TextView? = null
    private var etBookSourceName: EditText? = null
    private var etBookSourceMobile: EditText? = null
    private var etBookReferralBenefit: EditText? = null
    private var etBookCef: EditText? = null
    private var tvBookDate: TextView? = null
    private var tvBookProject: TextView? = null
    private var tvBookPlot: TextView? = null
    private var tvBookProperty: TextView? = null
    private var tvBookMode: TextView? = null
    private var ivBookVisitYes: ImageView? = null
    private var ivBookVisitNo: ImageView? = null
    private var ivBookDuplicate: ImageView? = null
    private var groupBookSiteVisit: View? = null
    private var etBookSvName: EditText? = null
    private var etBookSvMobile: EditText? = null
    private var groupBookSecondaryCampaign: View? = null
    private var etBookSecondaryCampaign: EditText? = null
    private var rowBookVisitSourceStatus: View? = null
    private var tvBookVisitSourceStatus: TextView? = null

    // Booking source auto-mapping (web booking form parity, see BookingSourceRules).
    // Client Source list from /api/bookings/client-source-options; null = use the fallback.
    private var bookingClientSourceOptions: List<String>? = null
    private var bookingCampaignOptions: List<String> = emptyList()
    private var bookingClientSourceOptionsKey: String? = null
    // Which source/staff values were filled automatically vs edited by hand.
    private val bookingSourcePrefill = BookingSourceRules.AutoPrefill()
    // Customer-mobile lookup and the SV-mobile lookup (rule 4).
    private val customerVisitLookup = VisitSourceLookup()
    private val svVisitLookup = VisitSourceLookup()
    private var activeVisitSource: BookingVisitSource? = null
    private var lastDifferentSvMobile: Boolean = false
    // True while a lookup result is written into the form, so those writes
    // don't count as manual edits.
    private var applyingVisitSource: Boolean = false

    private class VisitSourceLookup {
        var key: String? = null
        var job: Job? = null
        var loading: Boolean = false
        var failed: Boolean = false
        var source: BookingVisitSource? = null
    }

    // Charges
    private var etChargeBookingCost: EditText? = null
    private var etChargeGuidelineValue: EditText? = null
    private var etChargeSpecialConsideration: EditText? = null
    private var etChargeDiscountApprovedBy: EditText? = null
    private var etChargeScReason: EditText? = null
    private var etChargeScValidity: EditText? = null
    private var etChargePromoOffers: EditText? = null
    private var tvChargePromoTnc: TextView? = null
    private var etChargePromoValue: EditText? = null
    private var etChargeOfferValidity: EditText? = null

    // Payment
    private var etPayRegCharges: EditText? = null
    private var groupBookingChargesAdvance: View? = null
    private var groupBookingPaymentSchedule: View? = null
    private var etPayGstAmount: EditText? = null
    private var ivPayGstApplicable: ImageView? = null
    private var etPayDocCharges: EditText? = null
    private var etPayPattaCharges: EditText? = null
    private var etPayOtherCharges: EditText? = null
    private var ivPayOtherApplicable: ImageView? = null
    private var etPayAdvanceAmount: EditText? = null
    private var tvPayPaymentMode: TextView? = null
    private var lblPayLoanAmount: TextView? = null
    private var rowPayLoanAmount: View? = null
    private var etPayLoanAmount: EditText? = null
    // Loan customer (B) bank + branch (web parity).
    private var lblPayLoanBank: TextView? = null
    private var rowPayLoanBank: View? = null
    private var tvPayLoanBank: TextView? = null
    private var lblPayLoanBranch: TextView? = null
    private var rowPayLoanBranch: View? = null
    private var tvPayLoanBranch: TextView? = null
    private var loanBanksCache: List<LoanBank> = emptyList()
    private var tvPayMinimumAdvance: TextView? = null
    private var groupPayDigitalProof: View? = null
    private var etPayTransactionId: EditText? = null
    private var btnPayProofUpload: BookingUploadFieldView? = null
    private var groupPayInstrument: View? = null
    private var lblPayInstrumentNo: TextView? = null
    private var etPayInstrumentNo: EditText? = null
    private var etPayBankName: EditText? = null
    private var etPayBankBranch: EditText? = null
    private var tvPayInstrumentDate: TextView? = null
    private var tvPayPlan: TextView? = null
    private var etPayAllotDue: EditText? = null
    private var tvPayAllotDate: TextView? = null
    private var etPay2Mode: EditText? = null
    private var tvPay2Date: TextView? = null
    private var etPay3Mode: EditText? = null
    private var tvPay3Date: TextView? = null
    private var etPay4Mode: EditText? = null
    private var tvPay4Date: TextView? = null

    // Prefill Status Banners & Client Payable Summary (iOS Parity)
    private var tvPlotPrefillStatus: TextView? = null
    private var tvConversionPrefillStatus: TextView? = null
    private var cardClientPayableSummary: View? = null
    private var tvSummaryLandCost: TextView? = null
    private var tvSummaryGst: TextView? = null
    private var tvSummaryRegCharges: TextView? = null
    private var tvSummaryDocCharges: TextView? = null
    private var tvSummaryPattaCharges: TextView? = null
    private var tvSummaryOtherCharges: TextView? = null
    private var tvSummaryTotalPayable: TextView? = null
    private var tvSummaryMinAdvance: TextView? = null
    private var tvSummaryAdvanceEntered: TextView? = null
    private var tvSummaryBalanceAfterAdvance: TextView? = null
    private var tvPayPrefReg: TextView? = null

    // Staff
    private var tvStaffAvp: TextView? = null
    private var tvStaffGm: TextView? = null
    private var tvStaffSm: TextView? = null
    private var tvStaffBdo: TextView? = null
    private var tvStaffTelecaller: TextView? = null
    private var etStaffAadhar: EditText? = null
    private var etStaffPancard: EditText? = null
    private var btnStaffAadhaarUpload: BookingUploadFieldView? = null
    private var btnStaffAadhaarBackUpload: BookingUploadFieldView? = null
    private var btnStaffPanUpload: BookingUploadFieldView? = null
    private var btnStaffCefFrontUpload: BookingUploadFieldView? = null
    private var btnStaffCefBackUpload: BookingUploadFieldView? = null
    private var etStaffRefName1: EditText? = null
    private var etStaffRefMobile1: EditText? = null
    private var etStaffRefProf1: EditText? = null
    private var etStaffRefName2: EditText? = null
    private var etStaffRefMobile2: EditText? = null
    private var etStaffRefProf2: EditText? = null
    private var tvStaffDocPrep: TextView? = null
    private var ivStaffSaveDraft: ImageView? = null
    private var ivStaffSaveConfirmed: ImageView? = null

    // Site Visit body
    private var bodySiteVisit: View? = null
    private var tvSvProject: TextView? = null
    private var tvSvDate: TextView? = null
    private var tvSvTime: TextView? = null
    private var tvSvPickupTime: TextView? = null
    private var groupSvPickupTime: View? = null
    private var btnSvTravelOwn: TextView? = null
    private var btnSvTravelCab: TextView? = null
    private var etSvPickupAddress: EditText? = null
    private var btnSvPickupMap: TextView? = null
    private var tvSvPickupPin: TextView? = null
    private var svPickupLat: Double? = null
    private var svPickupLng: Double? = null
    private var svPickupMapsLink: String? = null
    private var tvSvIncharge: TextView? = null
    private var tvSvHod: TextView? = null
    private var tvSvAvp: TextView? = null
    private var tvSvGm: TextView? = null
    private var tvSvSm: TextView? = null
    private var etSvVisitorCount: EditText? = null
    private var siteVisitorRows: LinearLayout? = null

    // Postpone body — a next-visit date + a single reason box (simpler
    // than the Not Interested multi-reason checklist, which operators
    // were confusing it with). The chosen date is recorded in the notes
    // and the typed reason ships as the single postponeReasons entry the
    // backend's setOutcome requires for outcome="postponed".
    private var bodyPostpone: View? = null
    private var tvPostNextDate: TextView? = null
    private var etPostNotes: EditText? = null
    /** SV mode: "Booking Follow Up" reasons inside the follow-up card. */
    private var svFollowUpForm: SvFollowUpForm? = null

    // Not Interested body — mirrors the web's SV "Mark not interested"
    // dialog (NOT_INTERESTED_REASONS in app/marketing/site-visits/[id]/page.tsx):
    // 8 reason checkboxes, each with an inline per-reason detail input,
    // plus a general optional notes textarea.
    //
    // Each (checkbox, detail) pair is a paired view — the detail input
    // is GONE until the checkbox is ticked. Storage of the picked
    // values:
    //   - notInterestedReasons: List<String> of the web-canonical labels
    //   - notInterestedDetails: List<{reason, detail?}> aligned with
    //     the checked reasons (omits unchecked ones)
    //   - notes: optional general context
    private var bodyNotInterested: View? = null
    private var cbNiPrice: android.widget.CheckBox? = null
    private var etNiPriceDetail: EditText? = null
    private var cbNiDistance: android.widget.CheckBox? = null
    private var etNiDistanceDetail: EditText? = null
    private var cbNiLocation: android.widget.CheckBox? = null
    private var etNiLocationDetail: EditText? = null
    private var cbNiDevelopment: android.widget.CheckBox? = null
    private var etNiDevelopmentDetail: EditText? = null
    private var cbNiPlot: android.widget.CheckBox? = null
    private var etNiPlotDetail: EditText? = null
    private var cbNiLoan: android.widget.CheckBox? = null
    private var etNiLoanDetail: EditText? = null
    private var cbNiStaffApproach: android.widget.CheckBox? = null
    private var etNiStaffApproachDetail: EditText? = null
    private var cbNiDriverApproach: android.widget.CheckBox? = null
    private var etNiDriverApproachDetail: EditText? = null
    private var etNiNotes: EditText? = null

    // Site Visit selections + cache
    private var svProject: MarketingProject? = null
    private var svIncharge: StaffData? = null
    private var svHod: StaffData? = null
    private var svAvp: StaffData? = null
    private var svGm: StaffData? = null
    private var svSm: StaffData? = null
    private var svTravelMode: String? = null   // "own_vehicle" or "cab"
    private var svProjectCache: List<MarketingProject> = emptyList()
    private var svStaffCache: List<StaffData> = emptyList()

    // Booking selections + caches. These back the Booking sub-tab pickers;
    // the labels stay in the XML views, while these hold the IDs needed by
    // the web-parity createBooking mutation.
    private var bookingProject: MarketingProject? = null
    private var bookingUnit: InventoryUnit? = null
    private var bookingStaffAvp: StaffData? = null
    private var bookingStaffGm: StaffData? = null
    private var bookingStaffSm: StaffData? = null
    private var bookingStaffBdo: StaffData? = null
    private var bookingStaffTelecaller: StaffData? = null
    // Discount approver for a Special Consideration — must send the staff _id
    // (web parity), not the typed name, or the SC booking reference is invalid.
    private var bookingStaffDiscount: StaffData? = null
    private var bookingProjectCache: List<MarketingProject> = emptyList()
    private var bookingUnitCacheProjectId: String? = null
    private var bookingUnitCache: List<InventoryUnit> = emptyList()
    private var bookingStaffCache: List<StaffData> = emptyList()
    // GM / AVP IAM template rule for the booking General Manager picker and
    // the GM auto-fill (web parity). Null result = old behaviour.
    private val bookingGmRuleLoader by lazy { BookingGmTemplateRuleLoader(api) { session.bearerToken } }

    // "Edit" pill on the Client form header. Visible only after a
    // phone lookup actually returns a matching lead and the form is
    // prefilled. Two states:
    //   - inactive (default after prefill): pill is outlined, form
    //     fields are read-only so the user doesn't accidentally edit
    //     canonical lead data.
    //   - active (after tap): pill is filled green, form fields are
    //     editable; persistBooking pushes the new values back to the
    //     lead's manualProfile via /api/telecaller/leads/update.
    private var btnEdit: TextView? = null
    private var btnBack: TextView? = null
    private var btnClear: TextView? = null
    private var editEnabled: Boolean = false
    // _id of the lead the prefill came from; null when no match was
    // found. Drives whether the edit-push fires on submit.
    private var prefilledLeadId: String? = null
    private var lastLookedUpBookingPhone: String? = null
    private var bookingClientLookupJob: Job? = null

    // Last 6-digit pincode we successfully enriched. Without this the
    // TextWatcher would re-fire `/api/pincode` on every keystroke past
    // digit 6 (and on view-restore), spamming the proxy and racing the
    // user. Reset when the sheet recycles.
    private var lastEnrichedBookingPincode: String? = null
    private var btnSubmit: TextView? = null
    private var tvError: TextView? = null

    // ---- Lifecycle ------------------------------------------------------
    // Tracks whether the host MainActivity's bottom tab bar was visible
    // when this sheet opened. We hide the tab bar for the entire sheet
    // lifetime so the bottom 56dp of the form (Save / Reject buttons,
    // last fields) don't get clipped by the tab strip and so the slide-up
    // animation doesn't briefly composite tab-bar pixels through the
    // sheet's translucent background. Restored on dismiss to whatever
    // state the host had — works correctly both from root tabs (Marketing
    // → CP Visits, where the tab bar is visible) and from secondary
    // screens like CompletedVisitDetailFragment (where it's already
    // hidden and should stay that way).
    private var hostTabBarWasVisible: Boolean? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = BottomSheetDialog(requireContext(), theme)
        // Resize the dialog window when the IME comes up so the input
        // field and the Next button stay above the keyboard instead of
        // disappearing under it. The default for BottomSheetDialog is
        // ADJUST_NOTHING (edge-to-edge), which is exactly what hid the
        // bottom of the form before. Opting back into ADJUST_RESIZE +
        // decor-fits-system-windows brings classic IME behaviour back.
        dialog.window?.let { window ->
            window.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
            // Kill the default bottom-sheet slide-up window animation. It
            // snapshots the (white) window surface and slides that snapshot in,
            // which flashes for a frame behind the centre picker before the
            // sheet is hidden.
            window.setWindowAnimations(R.style.SheetNoWindowAnim)
            // Make the ENTIRE sheet window invisible from frame 0 (before it is
            // ever composited) by dropping window opacity to 0. This is the only
            // reliable way to stop the white sheet flashing behind the centre
            // picker — view/container alpha applied in the show listener always
            // races the first frame. revealSheet() restores opacity to 1 once an
            // outcome is chosen (the centre picker is a separate window, so it
            // stays fully visible on top meanwhile).
            window.attributes = window.attributes.apply { alpha = 0f }
        }
        dialog.setOnShowListener { di ->
            val sheet = (di as BottomSheetDialog)
                .findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.let {
                sheetContainerView = it
                // Full-screen PAGE presentation. The whole window is invisible
                // (window alpha 0, set in onCreateDialog) until an outcome is
                // chosen, so there's no white flash regardless of frame timing.
                it.layoutParams = it.layoutParams.apply {
                    height = ViewGroup.LayoutParams.MATCH_PARENT
                }
                val behavior = BottomSheetBehavior.from(it)
                behavior.peekHeight = resources.displayMetrics.heightPixels
                behavior.skipCollapsed = true
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
                behavior.isDraggable = true
                isCancelable = true
            }
            // Hide the host activity's bottom tab bar for the sheet's
            // lifetime. Without this the tab bar shows through the
            // translucent scrim during the slide-up animation (visible
            // glitch) and stays peeking under the sheet's rounded bottom
            // corners. Caching the prior state means we restore exactly
            // what was there on dismiss, even if the sheet was opened
            // from a secondary screen where the bar was already hidden.
            (activity as? com.manjugroups.m_connect.MainActivity)?.let { host ->
                if (hostTabBarWasVisible == null) {
                    hostTabBarWasVisible = host.isTabBarVisible()
                }
                host.setTabBarVisible(false)
            }
            // #80/UX: the outcome type still needs choosing (normal CP, or a
            // pure-SV row where SV isn't selectable). The sheet was hidden
            // (alpha 0) above, so float the reusable centre picker ON TOP of
            // the dimmed screen. Selecting an option reveals the sheet + form.
            // Forced/locked modes already set outcomeChosen, so they skip the
            // picker and just fade the full-screen form in.
            if (arguments?.getString(ARG_CP_OUTCOME) == OUTCOME_OTHER) {
                showOtherRemarksSheet()
            } else if (outcomeChosen) {
                revealSheet()
            } else {
                maybeShowOutcomePicker()
            }
        }
        return dialog
    }

    override fun onDismiss(dialog: android.content.DialogInterface) {
        // Tear down the centre picker if it's somehow still attached, so it
        // never leaks its window when the sheet goes away.
        outcomePickerDialog?.dismiss()
        outcomePickerDialog = null
        sheetContainerView = null
        // Restore the host's tab bar to whatever it was before we opened.
        // Runs on Reject / Confirm / Save / system-back / programmatic
        // dismiss — every exit path funnels through here.
        (activity as? com.manjugroups.m_connect.MainActivity)?.let { host ->
            val previous = hostTabBarWasVisible
            if (previous != null) {
                host.setTabBarVisible(previous)
            }
        }
        hostTabBarWasVisible = null
        super.onDismiss(dialog)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.dialog_cp_visit_complete, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        session = SessionManager(requireContext())
        cpClientPhone = arguments?.getString(ARG_CP_CLIENT_PHONE)

        bindTopTabs(view)
        bindSubTabs(view)
        bindBodies(view)
        bindClientFormFields(view)
        bindProfessionalFields(view)
        bindOfficeFields(view)
        bindBookingFields(view)
        bindChargesFields(view)
        bindPaymentFields(view)
        bindStaffFields(view)
        bindSiteVisitFields(view)
        bindPostponeFields(view)
        bindNotInterestedFields(view)

        btnEdit = view.findViewById(R.id.btnOutcomeEdit)
        btnEdit?.setOnClickListener { toggleEditMode() }
        btnBack = view.findViewById(R.id.btnOutcomeBack)
        btnBack?.setOnClickListener { goBackInBookingFlow() }
        btnClear = view.findViewById(R.id.btnOutcomeClear)
        btnClear?.setOnClickListener { clearBookingForm() }

        // Drag-handle row at the top of the sheet — tap to dismiss.
        // Drag-down dismiss is intentionally disabled (nested form
        // scrolls used to trigger it accidentally), so the handle
        // doubles as the close affordance.
        view.findViewById<View>(R.id.outcomeDragHandleRow)?.setOnClickListener {
            dismissAllowingStateLoss()
        }
        btnSubmit = view.findViewById(R.id.btnCpSubmit)
        tvError = view.findViewById(R.id.tvCpError)

        // Make the trailing " *" on every required-field label render
        // in destructive red so it visually pops the same way the
        // web's `<span className="text-destructive">*</span>` does.
        // The label texts in XML already carry the asterisk (e.g.
        // "Client Name *", "Booking Date *", "Client Phone Number *",
        // "Client Mobile Number *") — we just need to colour just the
        // star, not the whole label, on view bind.
        colorizeRequiredStarsRedRecursively(view as android.view.ViewGroup)

        // Wire booking-form draft auto-save AFTER all findViewById
        // calls so every EditText reference is non-null. Order:
        //   1. Build the manager with the bottom sheet's coroutine
        //      scope so debounced flushes survive a dismiss-and-
        //      reopen by tying lifetime to viewLifecycleOwner.
        //   2. Attach TextWatchers on every form EditText.
        //   3. Async fetch the most-recent draft (cloud OR local,
        //      whichever's newer) and apply it before the AI prefill
        //      from lookup runs so the operator's manual edits win
        //      the priority slot.
        draftManager = BookingDraftManager(
            context = requireContext(),
            api = api,
            scope = viewLifecycleOwner.lifecycleScope,
        )
        attachDraftWatchers()
        restoreDraftIfAny()
        cpLockedFooter = view.findViewById(R.id.cpLockedFooter)
        btnCpLockedReject = view.findViewById(R.id.btnCpLockedReject)
        btnCpLockedConfirm = view.findViewById(R.id.btnCpLockedConfirm)
        btnCpLockedCancel = view.findViewById(R.id.btnCpLockedCancel)

        // Whether TripNavigationFragment flagged this as an SV-fixed CP
        // (sv_cum_cp). For those we deliberately DO NOT pre-commit an outcome:
        // the "What happened with the client?" picker shows first, and
        // detectAndApplyLockedSvMode swaps to the locked Site Visit form ONLY
        // when the row is a genuine telecaller-fixed SV (applyLockedSvMode
        // dismisses the picker itself). The old code set outcomeChosen=true +
        // faded tabs synchronously to avoid a first-paint flicker, but that
        // made the show-listener reveal a form which async-detect then reverted
        // to the picker — the sheet flashed a form, closed it, and reopened a
        // form (the reported glitch). Keeping the sheet on the picker until
        // detect resolves removes the race entirely: the sheet is hidden
        // (alpha 0) behind the picker, so no form paints and nothing flickers.
        svFixedHint = arguments?.getBoolean(ARG_IS_SV_FIXED_HINT, false) == true

        // Pre-seed from args if the caller passed a standard outcome (skips the
        // chooser). Suppressed for sv_cum_cp so a caller-supplied / leaked CP
        // outcome cannot skip the picker or re-trigger the reveal-then-picker
        // glitch — the picker (or the SV lock) decides the outcome there.
        if (!svFixedHint) {
            arguments?.getString(ARG_CP_OUTCOME)?.takeIf { it.isNotBlank() }
                ?.let { ext ->
                    outcomeFromArg(ext)?.let {
                        activeOutcome = it
                        outcomeChosen = true
                        outcomeArgPreselected = true
                    }
                }
        }

        wireInteractions()
        renderState()

        // Check whether the CP visit was pre-fixed by the telecaller. If
        // so, lock the sheet to Site Visit and surface Reject / Confirm.
        detectAndApplyLockedSvMode()

        // Pure-SV outcome mode (no CP behind it). Disables the Site
        // Visit top tab and pre-selects Booking — only the Booking /
        // Postpone / Not Interested paths persist, and they route to
        // the siteVisits endpoints instead of the CP path.
        if (isSiteVisitMode) applySiteVisitOutcomeMode()

        // Standalone booking mode (Bookings page + button). Lock to
        // the Booking outcome tab so the user is creating a booking
        // from scratch, not recording an outcome against a visit.
        if (isStandaloneBookingMode) applyStandaloneBookingMode()
        // Booking source auto-mapping: Client Source list + the visit lock.
        loadClientSourceOptions()
        renderClientSourceLock()
        // The centre outcome-picker is triggered from onCreateDialog's show
        // listener (after the sheet window is fully attached) so the dialog
        // sits ON TOP of the sheet rather than being covered by it.
    }

    private fun maybeShowOutcomePicker() {
        if (outcomeChosen || !isAdded || dialog?.isShowing != true) return
        val options = enabledOutcomeOptions()
        if (options.isEmpty()) {
            // Nothing to pick — reveal the sheet so it isn't stuck hidden.
            revealSheet()
            return
        }
        if (options.size == 1) {
            // Only one outcome is possible — select it directly, no dialog.
            revealSheet()
            switchOutcome(outcomeFromKey(options.first().key))
            return
        }
        // The sheet is already hidden (alpha 0, set in the show listener) so
        // ONLY the centre picker floats over the screen. The full-screen form
        // is revealed once an outcome is chosen — the sheet + dialog never show
        // at once, and the sheet's white page never flashes.
        outcomePickerDialog?.dismiss()
        outcomePickerDialog = com.manjugroups.m_connect.ui.common.OutcomeSelectionDialog.show(
            context = requireContext(),
            title = "What happened with the client?",
            subtitle = "Choose an outcome to continue.",
            options = options,
            onSelect = { key ->
                outcomeInteractionStarted = true
                outcomePickerDialog = null
                when (key) {
                    "OTHER" -> showOtherRemarksSheet()
                    "CANCEL" -> showCancelReasonSheet()
                    "REJECT" -> onLockedRejectTap()
                    else -> {
                        revealSheet()
                        switchOutcome(outcomeFromKey(key))
                        if (key == "SITE_VISIT" && lockedFromProposedSv) {
                            configureLockedSiteVisitFooter()
                        }
                    }
                }
            },
            // Backed out without choosing — close the sheet. The user can tap
            // Complete outcome again to reopen the picker and pick correctly.
            onCancel = {
                outcomePickerDialog = null
                if (isAdded) dismissAllowingStateLoss()
            },
        )
    }

    /** Reveal the sheet once an outcome is chosen: restore the window opacity
     *  (it was held at 0 since onCreateDialog so nothing flashed behind the
     *  centre picker) with a short fade. Safe to call more than once. */
    private fun revealSheet() {
        val window = dialog?.window ?: return
        if (window.attributes.alpha >= 1f) return
        // Fade the window opacity 0 → 1 so the full-screen form appears smoothly.
        val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            addUpdateListener { anim ->
                dialog?.window?.let { w ->
                    w.attributes = w.attributes.apply { alpha = anim.animatedValue as Float }
                }
            }
        }
        animator.start()
    }

    /** Enabled outcomes for the picker. Disabled ones (e.g. Site Visit on a
     *  pure-SV row) are omitted so they never appear. */
    private fun enabledOutcomeOptions():
        List<com.manjugroups.m_connect.ui.common.OutcomeSelectionDialog.Option> {
        val opt = com.manjugroups.m_connect.ui.common.OutcomeSelectionDialog::Option
        val list = mutableListOf<com.manjugroups.m_connect.ui.common.OutcomeSelectionDialog.Option>()
        if (lockedFromProposedSv || svFixedHint) {
            // MMS-279: four outcomes for an SV-fixed CP, in this order. Site
            // Visit keeps the fixed date (confirm) or takes a new one
            // (reschedule) in the same form; Not Interested also covers a
            // cancelled visit; no Follow-up.
            svFixedCpOutcomeOptions().forEach { (key, label) ->
                list.add(opt(key, label, svFixedCpOutcomeIcon(key)))
            }
            return list
        }
        // An SV-cum-CP completion IS a site visit, so it uses the SV-style
        // outcome set (Booking / Follow up / Not Interested / Others) — the same
        // as pure-SV mode — rather than the CP set. Without this it showed the
        // CP options ("Site Visit", "Its Been Postponed") which don't apply.
        // New Client CP uses the standard four operational outcomes. Referral
        // capture is a separate required Yes/No question after the selected
        // outcome form is complete, so it never replaces the real outcome.
        if (isNewClientCpType(cpType)) {
            list.add(opt("BOOKING", "Converted as Booking", R.drawable.ic_outcome_booking))
            list.add(opt("SITE_VISIT", "Site Visit", R.drawable.ic_outcome_site_visit))
            list.add(opt("POSTPONE", "Follow-up", R.drawable.ic_outcome_postpone))
            list.add(opt("NOT_INTERESTED", "Client Not Interested", R.drawable.ic_outcome_not_interested))
            return list
        }
        val svStyle = isSiteVisitMode || cpType == "sv_cum_cp"
        val isSvCumCp = cpType == "sv_cum_cp"
        list.add(opt("BOOKING", "Converted as Booking", R.drawable.ic_outcome_booking))
        // Site Visit is not a valid outcome for a row that already IS a site
        // visit (pure-SV / sv_cum_cp) — mirror the disabled SV tab by hiding it.
        if (!svStyle) {
            list.add(opt("SITE_VISIT", "Site Visit", R.drawable.ic_outcome_site_visit))
        }
        // The wire value remains POSTPONE/postponed, but staff-facing CP text
        // consistently says Follow-up across every CP category.
        list.add(opt("POSTPONE",
            when {
                isSvCumCp -> "Follow-up"
                isSiteVisitMode -> "Not Booking"
                svStyle -> "Follow-up"
                else -> "Follow-up"
            },
            R.drawable.ic_outcome_postpone))
        list.add(opt("NOT_INTERESTED", "Client Not Interested", R.drawable.ic_outcome_not_interested))
        // SV-cum-CP can also be cancelled outright — client no-show / withdrawal
        // (VP). Closes the visit, its field visit and the daily task server-side.
        if (isSvCumCp) {
            list.add(opt("CANCEL", "Cancel Visit", R.drawable.ic_outcome_close))
        }
        // Pure SV retains the Others outcome. SV-confirmation CP (sv_cum_cp)
        // does NOT: it already closes through Booking / Postpone / Not
        // Interested / Cancel, which cover every real ending, so a free-text
        // "Others" only let a confirmation visit be closed without saying what
        // actually happened. Every other CP type still follows the approved
        // list in cpTypeSupportsOtherOutcome (which excludes sv_cum_cp).
        if (shouldOfferOtherOutcome(isPureSiteVisit = isSiteVisitMode, cpType = cpType)) {
            list.add(opt("OTHER", "Others", R.drawable.ic_chat_more_dots))
        }
        return list
    }

    private fun showOtherRemarksSheet() {
        if (otherRemarksShown || !isAdded) return
        otherRemarksShown = true
        childFragmentManager.setFragmentResultListener(
            com.manjugroups.m_connect.ui.common.OutcomeRemarksBottomSheet.RESULT_KEY,
            this,
        ) { _, result ->
            otherRemarksShown = false
            if (!result.getBoolean(
                    com.manjugroups.m_connect.ui.common.OutcomeRemarksBottomSheet.KEY_SUBMITTED,
                    false,
                )
            ) {
                if (!lockedFromProposedSv) dismissAllowingStateLoss()
                return@setFragmentResultListener
            }
            val remarks = result.getString(
                com.manjugroups.m_connect.ui.common.OutcomeRemarksBottomSheet.KEY_REMARKS,
            ).orEmpty().trim()
            val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID).orEmpty()
            if (!isSiteVisitMode && cpVisitId.isBlank()) {
                showError("Missing CP visit id")
                return@setFragmentResultListener
            }
            otherOutcomeSaving = true
            finalizeTerminalOutcome(cpVisitId, OUTCOME_OTHER, remarks)
        }
        com.manjugroups.m_connect.ui.common.OutcomeRemarksBottomSheet.newInstance(
            title = "Other outcome",
            subtitle = "Add remarks to explain why this visit is being closed.",
            hint = "What happened with the client?",
        ).showOnce(childFragmentManager, "other_outcome_remarks")
    }

    /** Ask once after the real outcome form is valid, then continue that save. */
    private fun requestReferralBeforeNewClientCompletion(onReady: () -> Unit): Boolean {
        if (!isNewClientCpType(cpType) || referralDecisionTaken) return false
        referralContinuation = onReady
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle("Any referrals?")
            .setMessage("Did this client refer another person?")
            .setPositiveButton("Yes") { _, _ -> showReferralCaptureSheet() }
            .setNegativeButton("No") { _, _ ->
                referralDecisionTaken = true
                pendingReferral = null
                referralContinuation?.also { referralContinuation = null }?.invoke()
            }
            .setOnCancelListener { referralContinuation = null }
            .show()
        return true
    }

    private fun showReferralCaptureSheet() {
        if (referralCaptureShown || !isAdded) return
        referralCaptureShown = true
        childFragmentManager.setFragmentResultListener(
            com.manjugroups.m_connect.ui.common.ReferralCaptureBottomSheet.RESULT_KEY,
            this,
        ) { _, result ->
            referralCaptureShown = false
            if (!result.getBoolean(
                    com.manjugroups.m_connect.ui.common.ReferralCaptureBottomSheet.KEY_SUBMITTED,
                    false,
                )
            ) {
                referralContinuation = null
                return@setFragmentResultListener
            }
            val name = result.getString(
                com.manjugroups.m_connect.ui.common.ReferralCaptureBottomSheet.KEY_NAME,
            ).orEmpty().trim()
            val phone = result.getString(
                com.manjugroups.m_connect.ui.common.ReferralCaptureBottomSheet.KEY_PHONE,
            ).orEmpty().trim()
            val address = result.getString(
                com.manjugroups.m_connect.ui.common.ReferralCaptureBottomSheet.KEY_ADDRESS,
            ).orEmpty().trim()
            pendingReferral = PendingReferral(name, phone, address)
            referralDecisionTaken = true
            referralContinuation?.also { referralContinuation = null }?.invoke()
        }
        com.manjugroups.m_connect.ui.common.ReferralCaptureBottomSheet.newInstance()
            .showOnce(childFragmentManager, "referral_capture")
    }

    private suspend fun recordPendingReferral(cpVisitId: String) {
        val referral = pendingReferral ?: return
        val response = geoApi.recordCpReferral(
            session.bearerToken,
            referralRequestId,
            RecordCpReferralRequest(
                id = cpVisitId,
                clientName = referral.name,
                mobileNumber = referral.phone,
                address = referral.address,
            ),
        )
        if (!response.success) {
            throw IllegalStateException(response.error ?: "Failed to save referral")
        }
    }

    /** SV-cum-CP "Cancel Visit" outcome: capture a reason, then cancel the CP
     *  visit server-side (closes the row, its field visit and the daily task).
     *  Reuses the shared remarks sheet for the reason. */
    private fun showCancelReasonSheet() {
        if (cancelReasonShown || !isAdded) return
        cancelReasonShown = true
        childFragmentManager.setFragmentResultListener(
            com.manjugroups.m_connect.ui.common.OutcomeRemarksBottomSheet.RESULT_KEY,
            this,
        ) { _, result ->
            cancelReasonShown = false
            if (!result.getBoolean(
                    com.manjugroups.m_connect.ui.common.OutcomeRemarksBottomSheet.KEY_SUBMITTED,
                    false,
                )
            ) {
                maybeShowOutcomePicker()
                return@setFragmentResultListener
            }
            val reason = result.getString(
                com.manjugroups.m_connect.ui.common.OutcomeRemarksBottomSheet.KEY_REMARKS,
            ).orEmpty().trim()
            val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID).orEmpty()
            if (cpVisitId.isBlank()) {
                showError("Missing CP visit id")
                return@setFragmentResultListener
            }
            finalizeCancel(cpVisitId, reason)
        }
        com.manjugroups.m_connect.ui.common.OutcomeRemarksBottomSheet.newInstance(
            title = "Cancel visit",
            subtitle = "Add a reason for cancelling this visit.",
            hint = "Why is this visit being cancelled?",
        ).showOnce(childFragmentManager, "cancel_reason")
    }

    private fun finalizeCancel(cpVisitId: String, reason: String) {
        if (reason.isBlank()) {
            showError("Cancellation remarks are required")
            return
        }
        btnSubmit?.let { ButtonLoader.start(it, "Cancelling") }
        btnCpLockedCancel?.let { ButtonLoader.start(it, "Cancelling") }
        btnCpLockedReject?.isClickable = false
        btnCpLockedConfirm?.isClickable = false
        otherOutcomeSaving = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = geoApi.cancelCpVisit(
                    session.bearerToken,
                    CancelCpVisitRequest(id = cpVisitId, reason = reason),
                )
                if (!resp.success) {
                    finishCtaSave(resp.error ?: "Failed to cancel visit")
                    return@launch
                }
                setFragmentResult(
                    RESULT_KEY,
                    bundleOf(KEY_CLIENT_MET to false, KEY_OUTCOME to "cancelled"),
                )
                dismissAllowingStateLoss()
            } catch (e: Exception) {
                val message = extractHttpErrorMessage(e) ?: e.message ?: "Network error"
                finishCtaSave(message)
            }
        }
    }

    private fun outcomeFromKey(key: String): Outcome = when (key) {
        "SITE_VISIT" -> Outcome.SITE_VISIT
        "POSTPONE" -> Outcome.POSTPONE
        "NOT_INTERESTED" -> Outcome.NOT_INTERESTED
        else -> Outcome.BOOKING
    }

    private fun applyStandaloneBookingMode() {
        view?.findViewById<TextView>(R.id.tvOutcomeTitle)?.text = "New Booking"
        view?.findViewById<TextView>(R.id.tvOutcomeSubtitle)?.text = "Booking form"
        view?.findViewById<View>(R.id.outcomeTopTabs)?.visibility = View.GONE
        btnEdit?.visibility = View.GONE
        btnBack?.visibility = View.VISIBLE
        btnClear?.visibility = View.VISIBLE
        editEnabled = true
        prefilledLeadId = null
        bookingSub = BookingSub.CLIENT
        bookingStep = BookingStep.CLIENT_FORM
        if (tvBookDate?.text?.toString()?.trim().isNullOrEmpty()) {
            tvBookDate?.text = SimpleDateFormat("dd/MM/yyyy", Locale.US)
                .format(Calendar.getInstance().time)
        }
        applyEditModeToFields(true)
        val projectId = arguments?.getString(ARG_STANDALONE_PROJECT_ID)
        val unitId = arguments?.getString(ARG_STANDALONE_UNIT_ID)
        if (!projectId.isNullOrBlank()) {
            bookingProject = MarketingProject(
                id = projectId,
                name = arguments?.getString(ARG_STANDALONE_PROJECT_NAME),
            )
            tvBookProject?.text = bookingProject?.name ?: "Selected project"
        }
        if (!unitId.isNullOrBlank() && !projectId.isNullOrBlank()) {
            bookingUnit = InventoryUnit(
                id = unitId,
                projectId = projectId,
                unitNumber = arguments?.getString(ARG_STANDALONE_UNIT_NUMBER),
                unitType = arguments?.getString(ARG_STANDALONE_UNIT_TYPE),
                status = "available",
            )
            tvBookPlot?.text = bookingUnit?.unitNumber ?: "Selected plot"
            bookingPropertyType(arguments?.getString(ARG_STANDALONE_UNIT_TYPE))
                ?.let { tvBookProperty?.text = it }
            loadBookingPlotPrefill(force = true)
        }
        prefillBookingClientFromMap(
            arguments?.getString(ARG_STANDALONE_CUSTOMER_PHONE),
            arguments?.getString(ARG_STANDALONE_CUSTOMER_NAME),
        )
        activeOutcome = Outcome.BOOKING
        outcomeChosen = true
        renderState()
    }

    private fun applySiteVisitOutcomeMode() {
        // The Site Visit tab itself makes no sense on a row that IS
        // already a site visit — fade + disable it.
        tabSiteVisit.cell?.isClickable = false
        tabSiteVisit.cell?.alpha = 0.35f
        tabPostpone.label?.text = "Not Booking"
        view?.findViewById<TextView>(R.id.tvPostDateLabel)?.text = "Follow-up date"
        view?.findViewById<TextView>(R.id.tvPostDateHelp)?.text =
            "When should the client be followed up."
        // The ticked reasons (below) carry the why; the typed box is extra notes.
        view?.findViewById<TextView>(R.id.tvPostReasonHelp)?.text = "Notes (optional)"
        view?.findViewById<TextView>(R.id.tvPostReasonSubtitle)?.text =
            "Anything else the telecaller should know."
        etPostNotes?.hint = "Notes for the telecaller"
        svFollowUpForm?.setVisible(true)

        // When launched from a specific SV outcome button, keep the
        // same shared form UI but remove the outcome switcher so the
        // operator only sees the form they chose.
        val lockedOutcome = siteVisitLockedOutcome
        if (lockedOutcome != null) {
            view?.findViewById<View>(R.id.outcomeTopTabs)?.visibility = View.GONE
            view?.findViewById<TextView>(R.id.tvOutcomeTitle)?.text = when (lockedOutcome) {
                Outcome.BOOKING -> "Converted as Booking"
                Outcome.POSTPONE -> if (isSiteVisitMode) "Not Booking" else "Follow-up"
                Outcome.NOT_INTERESTED -> "Client Not Interested"
                Outcome.SITE_VISIT -> "Site Visit"
            }
            view?.findViewById<TextView>(R.id.tvOutcomeSubtitle)?.text = when (lockedOutcome) {
                Outcome.BOOKING -> "Booking form"
                Outcome.POSTPONE -> "Follow-up details"
                Outcome.NOT_INTERESTED -> "Not interested reason"
                Outcome.SITE_VISIT -> "Site visit form"
            }
        }

        activeOutcome = lockedOutcome ?: Outcome.BOOKING
        // A specific locked outcome (opened straight into one form) skips the
        // picker. A pure-SV row with no locked outcome still shows the picker
        // (Booking / Follow up / Not Interested — Site Visit hidden).
        if (lockedOutcome != null) outcomeChosen = true
        renderState()
    }

    // ---- View binding helpers ------------------------------------------
    private fun bindTopTabs(view: View) {
        tabBooking = OutcomeTab(
            cell = view.findViewById(R.id.outcomeTopBooking),
            circle = view.findViewById(R.id.circleOutcomeTopBooking),
            label = view.findViewById(R.id.tvOutcomeTopBooking),
            indicator = view.findViewById(R.id.indicatorOutcomeTopBooking),
        )
        tabSiteVisit = OutcomeTab(
            cell = view.findViewById(R.id.outcomeTopSiteVisit),
            circle = view.findViewById(R.id.circleOutcomeTopSiteVisit),
            label = view.findViewById(R.id.tvOutcomeTopSiteVisit),
            indicator = view.findViewById(R.id.indicatorOutcomeTopSiteVisit),
        )
        tabPostpone = OutcomeTab(
            cell = view.findViewById(R.id.outcomeTopPostpone),
            circle = view.findViewById(R.id.circleOutcomeTopPostpone),
            label = view.findViewById(R.id.tvOutcomeTopPostpone),
            indicator = view.findViewById(R.id.indicatorOutcomeTopPostpone),
        )
        tabNotInterested = OutcomeTab(
            cell = view.findViewById(R.id.outcomeTopNotInterested),
            circle = view.findViewById(R.id.circleOutcomeTopNotInterested),
            label = view.findViewById(R.id.tvOutcomeTopNotInterested),
            indicator = view.findViewById(R.id.indicatorOutcomeTopNotInterested),
        )
    }

    private fun bindSubTabs(view: View) {
        subTabsScroll = view.findViewById(R.id.bookingSubTabsScroll)
        subTabClient = view.findViewById(R.id.subTabClientDetails)
        subTabProfessional = view.findViewById(R.id.subTabProfessionalDetails)
        subTabOffice = view.findViewById(R.id.subTabOfficeDetails)
        subTabBooking = view.findViewById(R.id.subTabBookingDetails)
        subTabCharges = view.findViewById(R.id.subTabChargesDetails)
        subTabPayment = view.findViewById(R.id.subTabPaymentDetails)
        subTabStaff = view.findViewById(R.id.subTabStaffDetails)
        subTabProfessional?.visibility = View.GONE
        subTabOffice?.visibility = View.GONE
        subTabCharges?.visibility = View.GONE
        subTabPayment?.visibility = View.GONE
    }

    private fun bindBodies(view: View) {
        bodyComingSoon = view.findViewById(R.id.bodyComingSoon)
        bodyFindClient = view.findViewById(R.id.bodyBookingFindClient)
        bodyClientForm = view.findViewById(R.id.bodyBookingClientForm)
        bodyProfessional = view.findViewById(R.id.bodyBookingProfessional)
        bodyOffice = view.findViewById(R.id.bodyBookingOffice)
        bodyBooking = view.findViewById(R.id.bodyBookingBooking)
        bodyCharges = view.findViewById(R.id.bodyBookingCharges)
        bodyPayment = view.findViewById(R.id.bodyBookingPayment)
        bodyStaff = view.findViewById(R.id.bodyBookingStaff)
    }

    private fun bindClientFormFields(view: View) {
        etClientMobile = view.findViewById(R.id.etOutcomeClientMobile)
        tvFormPhone = view.findViewById(R.id.tvFormClientPhone)
        tvFormTitle = view.findViewById(R.id.tvFormClientTitle)
        etFormName = view.findViewById(R.id.etFormClientName)
        etFormFather = view.findViewById(R.id.etFormFatherName)
        tvFormDob = view.findViewById(R.id.tvFormDob)
        tvFormAnniversary = view.findViewById(R.id.tvFormAnniversary)
        etFormAltNumber = view.findViewById(R.id.etFormAlternateNumber)
        etFormWhatsApp = view.findViewById(R.id.etFormWhatsApp)
        
        val rowFormSameAsPersonal = view.findViewById<View>(R.id.rowFormSameAsPersonal)
        val ivFormSameAsPersonal = view.findViewById<ImageView>(R.id.ivFormSameAsPersonal)
        rowFormSameAsPersonal?.setOnClickListener {
            formSameAsPersonalChecked = !formSameAsPersonalChecked
            ivFormSameAsPersonal?.setImageResource(
                if (formSameAsPersonalChecked) R.drawable.ic_outcome_checkbox_checked
                else R.drawable.ic_outcome_checkbox_empty
            )
            if (formSameAsPersonalChecked) {
                etFormWhatsApp?.setText(tvFormPhone?.text?.toString())
                etFormWhatsApp?.isEnabled = false
            } else {
                etFormWhatsApp?.isEnabled = true
            }
        }
        
        etFormEmail = view.findViewById(R.id.etFormEmail)
        tvFormNationality = view.findViewById(R.id.tvFormNationality)
        imgClientPhoto = view.findViewById(R.id.imgClientPhoto)
        tvClientImageName = view.findViewById(R.id.tvClientImageName)
        btnClientImageAction = view.findViewById(R.id.btnClientImageAction)
        cardClientImageUpload = view.findViewById(R.id.cardClientImageUpload)
        tvClientImageAction = view.findViewById(R.id.tvClientImageAction)
        rowClientImagePreview = view.findViewById(R.id.rowClientImagePreview)
        // The dashed card uploads/replaces; the pill's Remove only clears.
        cardClientImageUpload?.setOnClickListener { openClientImageCamera() }
        btnClientImageAction?.setOnClickListener {
            clientImageStorageId = null
            clientImageFileName = null
            clientImageLocalUri = null
            renderClientImage()
        }
        renderClientImage()
        etFormHomeDoorNo = view.findViewById(R.id.etFormHomeDoorNo)
        etFormHomeStreet = view.findViewById(R.id.etFormHomeStreet)
        etFormHomeAddress = view.findViewById(R.id.etFormHomeAddress)
        etFormHomeAddressLine2 = view.findViewById(R.id.etFormHomeAddressLine2)
        etFormPincode = view.findViewById(R.id.etFormPincode)
        etFormState = view.findViewById(R.id.etFormState)
        etFormDistrict = view.findViewById(R.id.etFormDistrict)
        etFormLocationMap = view.findViewById(R.id.etFormLocationMap)
        // Pincode → Location/District/State auto-fill. Mirrors the web's
        // usePincodeLocationEnrichment effect in mms-external-leads.tsx.
        // The post-office Name from India Post IS the locality (e.g.
        // 600083 → "Ashok Nagar"). We only ever fill blank fields, so a
        // manual entry from the operator always wins. The lookup itself
        // is throttled inside PincodeLookup (60s cache + dedup), but we
        // ALSO guard here with lastEnrichedBookingPincode so the same
        // pin doesn't re-fire as the user keeps typing or re-opens the
        // sheet.
        etFormPincode?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val pin = s?.toString()?.trim().orEmpty().filter { it.isDigit() }
                if (pin.length != 6) return
                if (pin == lastEnrichedBookingPincode) return
                lastEnrichedBookingPincode = pin
                enrichBookingPincode(pin)
            }
        })
        val phoneWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (formSameAsPersonalChecked) {
                    etFormWhatsApp?.setText(s?.toString())
                }
                val raw = s?.toString()?.trim().orEmpty()
                val digits = raw.filter { it.isDigit() }.takeLast(10)
                if (digits.length < 10) {
                    // Drop the visit-source result of the previous number.
                    refreshVisitSourceLookups()
                    return
                }
                if (digits == lastLookedUpBookingPhone) {
                    if (bookingClientLookupJob?.isActive != true) refreshVisitSourceLookups()
                    return
                }
                lastLookedUpBookingPhone = digits
                lookupAndPrefillClientByPhone(digits)
            }
        }
        etClientMobile?.addTextChangedListener(phoneWatcher)
        (tvFormPhone as? EditText)?.addTextChangedListener(phoneWatcher)
    }

    private fun bindProfessionalFields(view: View) {
        tvProfProfession = view.findViewById(R.id.tvProfProfession)
        tvProfDepartment = view.findViewById(R.id.tvProfDepartment)
        groupProfDepartment = view.findViewById(R.id.groupProfDepartment)
        groupProfOtherDepartment = view.findViewById(R.id.groupProfOtherDepartment)
        etProfOtherDepartment = view.findViewById(R.id.etProfOtherDepartment)
        etProfDesignation = view.findViewById(R.id.etProfDesignation)
        etProfIncome = view.findViewById(R.id.etProfIncome)
    }

    private fun bindOfficeFields(view: View) {
        etOfficeName = view.findViewById(R.id.etOfficeName)
        etOfficeEmail = view.findViewById(R.id.etOfficeEmail)
        etOfficeMobile = view.findViewById(R.id.etOfficeMobile)
        etOfficePhone = view.findViewById(R.id.etOfficePhone)
        etOfficeDoorNo = view.findViewById(R.id.etOfficeDoorNo)
        etOfficeStreet = view.findViewById(R.id.etOfficeStreet)
        etOfficeAddress = view.findViewById(R.id.etOfficeAddress)
        etOfficeAddressLine2 = view.findViewById(R.id.etOfficeAddressLine2)
        etOfficeArea = view.findViewById(R.id.etOfficeArea)
        etOfficePincode = view.findViewById(R.id.etOfficePincode)
    }

    private fun bindBookingFields(view: View) {
        tvBookType = view.findViewById(R.id.tvBookType)
        groupBookConversion = view.findViewById(R.id.groupBookConversion)
        groupBookConversionManual = view.findViewById(R.id.groupBookConversionManual)
        groupBookConversionLinked = view.findViewById(R.id.groupBookConversionLinked)
        tvBookConversionSource = view.findViewById(R.id.tvBookConversionSource)
        etBookConversionProject = view.findViewById(R.id.etBookConversionProject)
        etBookConversionPlot = view.findViewById(R.id.etBookConversionPlot)
        etBookConversionCredit = view.findViewById(R.id.etBookConversionCredit)
        etBookConversionNotes = view.findViewById(R.id.etBookConversionNotes)
        groupBookConversionNotes = view.findViewById(R.id.groupBookConversionNotes)
        etBookConversionSourceBooking = view.findViewById(R.id.etBookConversionSourceBooking)
        groupBookExchange = view.findViewById(R.id.groupBookExchange)
        groupBookExchangeManual = view.findViewById(R.id.groupBookExchangeManual)
        groupBookExchangeLinkedInternal = view.findViewById(R.id.groupBookExchangeLinkedInternal)
        groupBookExchangeLinked = view.findViewById(R.id.groupBookExchangeLinked)
        tvBookExchangeSource = view.findViewById(R.id.tvBookExchangeSource)
        etBookExchangeExtent = view.findViewById(R.id.etBookExchangeExtent)
        tvBookExchangeInternalProject = view.findViewById(R.id.tvBookExchangeInternalProject)
        tvBookExchangeInternalPlot = view.findViewById(R.id.tvBookExchangeInternalPlot)
        tvBookExchangeInternalStatus = view.findViewById(R.id.tvBookExchangeInternalStatus)
        etBookExchangeMobile = view.findViewById(R.id.etBookExchangeMobile)
        etBookExchangeSourceBooking = view.findViewById(R.id.etBookExchangeSourceBooking)
        tvBookExchangeLinkedProperty = view.findViewById(R.id.tvBookExchangeLinkedProperty)
        cardBookExchangeSummary = view.findViewById(R.id.cardBookExchangeSummary)
        tvBookSummaryLabel1 = view.findViewById(R.id.tvBookSummaryLabel1)
        tvBookSummaryValue1 = view.findViewById(R.id.tvBookSummaryValue1)
        tvBookSummaryLabel2 = view.findViewById(R.id.tvBookSummaryLabel2)
        tvBookSummaryValue2 = view.findViewById(R.id.tvBookSummaryValue2)
        tvBookSummaryLabel3 = view.findViewById(R.id.tvBookSummaryLabel3)
        tvBookSummaryValue3 = view.findViewById(R.id.tvBookSummaryValue3)
        tvBookSummaryLabel4 = view.findViewById(R.id.tvBookSummaryLabel4)
        tvBookSummaryValue4 = view.findViewById(R.id.tvBookSummaryValue4)
        groupBookExchangeValue = view.findViewById(R.id.groupBookExchangeValue)
        lblBookExchangeValue = view.findViewById(R.id.lblBookExchangeValue)
        etBookExchangeValue = view.findViewById(R.id.etBookExchangeValue)
        tvBookExchangeBalance = view.findViewById(R.id.tvBookExchangeBalance)
        etBookExchangeNotes = view.findViewById(R.id.etBookExchangeNotes)
        tvBookSource = view.findViewById(R.id.tvBookSource)
        etBookSourceName = view.findViewById(R.id.etBookSourceName)
        etBookSourceMobile = view.findViewById(R.id.etBookSourceMobile)
        etBookReferralBenefit = view.findViewById(R.id.etBookReferralBenefit)
        etBookCef = view.findViewById(R.id.etBookCef)
        tvBookDate = view.findViewById(R.id.tvBookDate)
        tvBookProject = view.findViewById(R.id.tvBookProject)
        tvBookPlot = view.findViewById(R.id.tvBookPlot)
        tvBookProperty = view.findViewById(R.id.tvBookProperty)
        tvBookMode = view.findViewById(R.id.tvBookMode)
        ivBookVisitYes = view.findViewById(R.id.ivBookVisitYes)
        ivBookVisitNo = view.findViewById(R.id.ivBookVisitNo)
        ivBookDuplicate = view.findViewById(R.id.ivBookDuplicate)
        groupBookSiteVisit = view.findViewById(R.id.groupBookSiteVisit)
        etBookSvName = view.findViewById(R.id.etBookSvName)
        etBookSvMobile = view.findViewById(R.id.etBookSvMobile)
        tvPlotPrefillStatus = view.findViewById(R.id.tvPlotPrefillStatus)
        tvConversionPrefillStatus = view.findViewById(R.id.tvConversionPrefillStatus)
        bindBookingSourceFields(view)
    }

    private fun bindChargesFields(view: View) {
        etChargeBookingCost = view.findViewById(R.id.etChargeBookingCost)
        etChargeGuidelineValue = view.findViewById(R.id.etChargeGuidelineValue)
        etChargeSpecialConsideration = view.findViewById(R.id.etChargeSpecialConsideration)
        etChargeDiscountApprovedBy = view.findViewById(R.id.etChargeDiscountApprovedBy)
        etChargeScReason = view.findViewById(R.id.etChargeScReason)
        etChargeScValidity = view.findViewById(R.id.etChargeScValidity)
        etChargePromoOffers = view.findViewById(R.id.etChargePromoOffers)
        tvChargePromoTnc = view.findViewById(R.id.tvChargePromoTnc)
        etChargePromoValue = view.findViewById(R.id.etChargePromoValue)
        etChargeOfferValidity = view.findViewById(R.id.etChargeOfferValidity)
    }

    private fun bindPaymentFields(view: View) {
        groupBookingChargesAdvance = view.findViewById(R.id.groupBookingChargesAdvance)
        groupBookingPaymentSchedule = view.findViewById(R.id.groupBookingPaymentSchedule)
        etPayRegCharges = view.findViewById(R.id.etPayRegCharges)
        etPayGstAmount = view.findViewById(R.id.etPayGstAmount)
        ivPayGstApplicable = view.findViewById(R.id.ivPayGstApplicable)
        etPayDocCharges = view.findViewById(R.id.etPayDocCharges)
        etPayPattaCharges = view.findViewById(R.id.etPayPattaCharges)
        etPayOtherCharges = view.findViewById(R.id.etPayOtherCharges)
        ivPayOtherApplicable = view.findViewById(R.id.ivPayOtherApplicable)
        etPayAdvanceAmount = view.findViewById(R.id.etPayAdvanceAmount)
        tvPayPaymentMode = view.findViewById(R.id.tvPayPaymentMode)
        lblPayLoanAmount = view.findViewById(R.id.lblPayLoanAmount)
        rowPayLoanAmount = view.findViewById(R.id.rowPayLoanAmount)
        etPayLoanAmount = view.findViewById(R.id.etPayLoanAmount)
        lblPayLoanBank = view.findViewById(R.id.lblPayLoanBank)
        rowPayLoanBank = view.findViewById(R.id.rowPayLoanBank)
        tvPayLoanBank = view.findViewById(R.id.tvPayLoanBank)
        lblPayLoanBranch = view.findViewById(R.id.lblPayLoanBranch)
        rowPayLoanBranch = view.findViewById(R.id.rowPayLoanBranch)
        tvPayLoanBranch = view.findViewById(R.id.tvPayLoanBranch)
        tvPayMinimumAdvance = view.findViewById(R.id.tvPayMinimumAdvance)

        cardClientPayableSummary = view.findViewById(R.id.cardClientPayableSummary)
        tvSummaryLandCost = view.findViewById(R.id.tvSummaryLandCost)
        tvSummaryGst = view.findViewById(R.id.tvSummaryGst)
        tvSummaryRegCharges = view.findViewById(R.id.tvSummaryRegCharges)
        tvSummaryDocCharges = view.findViewById(R.id.tvSummaryDocCharges)
        tvSummaryPattaCharges = view.findViewById(R.id.tvSummaryPattaCharges)
        tvSummaryOtherCharges = view.findViewById(R.id.tvSummaryOtherCharges)
        tvSummaryTotalPayable = view.findViewById(R.id.tvSummaryTotalPayable)
        tvSummaryMinAdvance = view.findViewById(R.id.tvSummaryMinAdvance)
        tvSummaryAdvanceEntered = view.findViewById(R.id.tvSummaryAdvanceEntered)
        tvSummaryBalanceAfterAdvance = view.findViewById(R.id.tvSummaryBalanceAfterAdvance)
        groupPayDigitalProof = view.findViewById(R.id.groupPayDigitalProof)
        etPayTransactionId = view.findViewById(R.id.etPayTransactionId)
        btnPayProofUpload = view.findViewById(R.id.btnPayProofUpload)
        groupPayInstrument = view.findViewById(R.id.groupPayInstrument)
        lblPayInstrumentNo = view.findViewById(R.id.lblPayInstrumentNo)
        etPayInstrumentNo = view.findViewById(R.id.etPayInstrumentNo)
        etPayBankName = view.findViewById(R.id.etPayBankName)
        etPayBankBranch = view.findViewById(R.id.etPayBankBranch)
        tvPayInstrumentDate = view.findViewById(R.id.tvPayInstrumentDate)
        tvPayPlan = view.findViewById(R.id.tvPayPlan)
        etPayAllotDue = view.findViewById(R.id.etPayAllotDue)
        tvPayAllotDate = view.findViewById(R.id.tvPayAllotDate)
        etPay2Mode = view.findViewById(R.id.etPay2Mode)
        tvPay2Date = view.findViewById(R.id.tvPay2Date)
        etPay3Mode = view.findViewById(R.id.etPay3Mode)
        tvPay3Date = view.findViewById(R.id.tvPay3Date)
        etPay4Mode = view.findViewById(R.id.etPay4Mode)
        tvPay4Date = view.findViewById(R.id.tvPay4Date)
        tvPayPrefReg = view.findViewById(R.id.tvPayPrefReg)
        val recomputeWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (isUpdatingFields || draftSuppressSave) return
                applySpecialConsiderationVisibility()
                recomputeBookingFinanceDerivedFields()
            }
        }
        etChargeBookingCost?.addTextChangedListener(recomputeWatcher)
        etChargeSpecialConsideration?.addTextChangedListener(recomputeWatcher)
        etChargeGuidelineValue?.addTextChangedListener(recomputeWatcher)
        etPayAdvanceAmount?.addTextChangedListener(recomputeWatcher)
        etPayRegCharges?.addTextChangedListener(recomputeWatcher)
        etPayGstAmount?.addTextChangedListener(recomputeWatcher)
        etPayDocCharges?.addTextChangedListener(recomputeWatcher)
        etPayPattaCharges?.addTextChangedListener(recomputeWatcher)
        etPayOtherCharges?.addTextChangedListener(recomputeWatcher)
        etPayLoanAmount?.addTextChangedListener(recomputeWatcher)
        etBookConversionCredit?.addTextChangedListener(recomputeWatcher)
        etBookExchangeValue?.addTextChangedListener(recomputeWatcher)
        applySpecialConsiderationVisibility()
        applyAdvancePaymentVisibility()
    }

    private fun bindStaffFields(view: View) {
        tvStaffAvp = view.findViewById(R.id.tvStaffAvp)
        tvStaffGm = view.findViewById(R.id.tvStaffGm)
        tvStaffSm = view.findViewById(R.id.tvStaffSm)
        tvStaffBdo = view.findViewById(R.id.tvStaffBdo)
        tvStaffTelecaller = view.findViewById(R.id.tvStaffTelecaller)
        etStaffAadhar = view.findViewById(R.id.etStaffAadhar)
        etStaffPancard = view.findViewById(R.id.etStaffPancard)
        btnStaffAadhaarUpload = view.findViewById(R.id.btnStaffAadhaarUpload)
        btnStaffAadhaarBackUpload = view.findViewById(R.id.btnStaffAadhaarBackUpload)
        btnStaffPanUpload = view.findViewById(R.id.btnStaffPanUpload)
        btnStaffCefFrontUpload = view.findViewById(R.id.btnStaffCefFrontUpload)
        btnStaffCefBackUpload = view.findViewById(R.id.btnStaffCefBackUpload)
        etStaffRefName1 = view.findViewById(R.id.etStaffRefName1)
        etStaffRefMobile1 = view.findViewById(R.id.etStaffRefMobile1)
        etStaffRefProf1 = view.findViewById(R.id.etStaffRefProf1)
        etStaffRefName2 = view.findViewById(R.id.etStaffRefName2)
        etStaffRefMobile2 = view.findViewById(R.id.etStaffRefMobile2)
        etStaffRefProf2 = view.findViewById(R.id.etStaffRefProf2)
        tvStaffDocPrep = view.findViewById(R.id.tvStaffDocPrep)
        ivStaffSaveDraft = view.findViewById(R.id.ivStaffSaveDraft)
        ivStaffSaveConfirmed = view.findViewById(R.id.ivStaffSaveConfirmed)
    }

    private fun bindPostponeFields(view: View) {
        bodyPostpone = view.findViewById(R.id.bodyPostpone)
        tvPostNextDate = view.findViewById(R.id.tvPostNextDate)
        etPostNotes = view.findViewById(R.id.etPostNotes)
        svFollowUpForm = SvFollowUpForm(view, viewLifecycleOwner.lifecycleScope, onSpeak = ::onRecordRemarksTapped)
        // Next-visit date can't be in the past — a postpone always moves
        // the visit forward.
        view.findViewById<View>(R.id.rowPostNextDate)?.setOnClickListener {
            pickDate(
                tvPostNextDate,
                minDateMillis = System.currentTimeMillis(),
                maxDateMillis = followUpWindowMaxMillis(),
            )
        }
        // Booking CP: offer a site visit as an alternative to postponing (VP).
        // Reuses the existing Site Visit outcome (convertToSiteVisit).
        view.findViewById<com.google.android.material.button.MaterialButton>(
            R.id.btnPostponeOfferSv,
        )?.apply {
            visibility = if (cpType == "booking_cp") View.VISIBLE else View.GONE
            setOnClickListener { switchOutcome(Outcome.SITE_VISIT) }
        }
    }

    /** VP follow-up window cap for the postpone / next-visit date: a collection
     *  follow-up may land within 5 days and a booking-CP postpone within 7.
     *  Anchored at today; other cpTypes are uncapped (null). Mirrors the
     *  setOutcome server-side check so the picker can't offer an invalid date.
     *  Uses the effective purpose (Joint CP → jointCpCategory), as the server
     *  does; a Joint Booking CP picker used to offer any date and the save
     *  then failed. */
    private fun followUpWindowMaxMillis(): Long? {
        val days = com.manjugroups.m_connect.ui.marketing.cpFollowUpWindowDays(
            cpType = detailCpType?.takeIf { it.isNotBlank() } ?: cpType,
            jointCpCategory = detailJointCpCategory,
        ) ?: return null
        return Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, days)
        }.timeInMillis
    }

    private fun bindNotInterestedFields(view: View) {
        bodyNotInterested = view.findViewById(R.id.bodyNotInterested)
        cbNiPrice = view.findViewById(R.id.cbNiPrice)
        etNiPriceDetail = view.findViewById(R.id.etNiPriceDetail)
        cbNiDistance = view.findViewById(R.id.cbNiDistance)
        etNiDistanceDetail = view.findViewById(R.id.etNiDistanceDetail)
        cbNiLocation = view.findViewById(R.id.cbNiLocation)
        etNiLocationDetail = view.findViewById(R.id.etNiLocationDetail)
        cbNiDevelopment = view.findViewById(R.id.cbNiDevelopment)
        etNiDevelopmentDetail = view.findViewById(R.id.etNiDevelopmentDetail)
        cbNiPlot = view.findViewById(R.id.cbNiPlot)
        etNiPlotDetail = view.findViewById(R.id.etNiPlotDetail)
        cbNiLoan = view.findViewById(R.id.cbNiLoan)
        etNiLoanDetail = view.findViewById(R.id.etNiLoanDetail)
        cbNiStaffApproach = view.findViewById(R.id.cbNiStaffApproach)
        etNiStaffApproachDetail = view.findViewById(R.id.etNiStaffApproachDetail)
        cbNiDriverApproach = view.findViewById(R.id.cbNiDriverApproach)
        etNiDriverApproachDetail = view.findViewById(R.id.etNiDriverApproachDetail)
        etNiNotes = view.findViewById(R.id.etNiNotes)
        // Toggle each per-reason detail input as its checkbox is
        // ticked — matches the web pattern where the detail input
        // only appears AFTER the reason is selected. Same behaviour
        // for both modes (CP serialises into notes; SV ships them
        // as notInterestedDetails to the backend).
        wireNotInterestedDetailVisibility()
    }

    private fun wireNotInterestedDetailVisibility() {
        val pairs = niReasonPairs()
        pairs.forEach { (cb, detail) ->
            // Initial sync — sheet may be re-opened with prior state
            // restored elsewhere later, but for now nothing pre-checks.
            detail?.visibility = if (cb?.isChecked == true) View.VISIBLE else View.GONE
            cb?.setOnCheckedChangeListener { _, isChecked ->
                detail?.visibility = if (isChecked) View.VISIBLE else View.GONE
                if (!isChecked) detail?.setText("")
            }
        }
    }

    /**
     * Returns the (checkbox, detail-input) pairs in the SAME order as
     * the web's NOT_INTERESTED_REASONS so labels and array indices stay
     * aligned across the two surfaces.
     */
    private fun niReasonPairs(): List<Pair<android.widget.CheckBox?, EditText?>> = listOf(
        cbNiPrice to etNiPriceDetail,
        cbNiDistance to etNiDistanceDetail,
        cbNiLocation to etNiLocationDetail,
        cbNiDevelopment to etNiDevelopmentDetail,
        cbNiPlot to etNiPlotDetail,
        cbNiLoan to etNiLoanDetail,
        cbNiStaffApproach to etNiStaffApproachDetail,
        cbNiDriverApproach to etNiDriverApproachDetail,
    )

    /**
     * The 8 web-canonical reason labels in display order. Must match
     * NOT_INTERESTED_REASONS in
     * app/marketing/site-visits/[id]/page.tsx byte-for-byte so a row
     * saved by mobile reads identically from the web admin.
     */
    private val NI_REASON_LABELS = listOf(
        "Price",
        "Distance",
        "Location",
        "Development in sourcing area",
        "Preferred plot not choice",
        "Loan eligibility",
        "Internal staff approach or behaviour",
        "Driver approach or behaviour",
    )

    private fun bindSiteVisitFields(view: View) {
        bodySiteVisit = view.findViewById(R.id.bodySiteVisit)
        tvSvProject = view.findViewById(R.id.tvSvProject)
        tvSvDate = view.findViewById(R.id.tvSvDate)
        tvSvTime = view.findViewById(R.id.tvSvTime)
        tvSvPickupTime = view.findViewById(R.id.tvSvPickupTime)
        groupSvPickupTime = view.findViewById(R.id.groupSvPickupTime)
        btnSvTravelOwn = view.findViewById(R.id.btnSvTravelOwn)
        btnSvTravelCab = view.findViewById(R.id.btnSvTravelCab)
        etSvPickupAddress = view.findViewById(R.id.etSvPickupAddress)
        btnSvPickupMap = view.findViewById(R.id.btnSvPickupMap)
        tvSvPickupPin = view.findViewById(R.id.tvSvPickupPin)
        tvSvIncharge = view.findViewById(R.id.tvSvIncharge)
        tvSvHod = view.findViewById(R.id.tvSvHod)
        tvSvAvp = view.findViewById(R.id.tvSvAvp)
        tvSvGm = view.findViewById(R.id.tvSvGm)
        tvSvSm = view.findViewById(R.id.tvSvSm)
        etSvVisitorCount = view.findViewById(R.id.etSvVisitorCount)
        siteVisitorRows = view.findViewById(R.id.siteVisitorRows)
    }

    private fun renderSvPickupPin() {
        val lat = svPickupLat
        val lng = svPickupLng
        tvSvPickupPin?.apply {
            if (lat == null || lng == null) {
                visibility = View.GONE
            } else {
                text = "Pinned: ${String.format(java.util.Locale.US, "%.5f, %.5f", lat, lng)}"
                visibility = View.VISIBLE
            }
        }
    }

    // ---- Wire all interactions -----------------------------------------
    private fun wireInteractions() {
        // Top tabs
        tabBooking.cell?.setOnClickListener { switchOutcome(Outcome.BOOKING) }
        tabSiteVisit.cell?.setOnClickListener { switchOutcome(Outcome.SITE_VISIT) }
        tabPostpone.cell?.setOnClickListener { switchOutcome(Outcome.POSTPONE) }
        tabNotInterested.cell?.setOnClickListener { switchOutcome(Outcome.NOT_INTERESTED) }

        // Sub-tab navigation: forward must still go through Next so
        // per-step validation runs (required fields, etc.). BACKWARD
        // and re-visiting an already-seen sub-tab is allowed via tap
        // — the operator often realises they typed something wrong on
        // an earlier tab while filling a later one. Gating is on
        // `maxVisitedBookingSub` so an unvisited future tab can't be
        // tap-skipped past validation.
        fun wireSubTabJump(pill: TextView?, target: BookingSub) {
            pill?.isClickable = true
            pill?.isFocusable = true
            pill?.setOnClickListener {
                if (activeOutcome != Outcome.BOOKING) return@setOnClickListener
                if (target == bookingSub) return@setOnClickListener
                // Free navigation: any sub-tab can be jumped to in any
                // order. The operator often has details for a later tab
                // ready before an earlier one is complete (e.g. they
                // already have the payment mode but are still finding
                // the client's pincode). Submit-time validation in
                // `confirmationMissingFields` is the gate that prevents
                // an incomplete form from being saved.
                switchBookingSub(target)
            }
        }
        wireSubTabJump(subTabClient, BookingSub.CLIENT)
        wireSubTabJump(subTabProfessional, BookingSub.PROFESSIONAL)
        wireSubTabJump(subTabOffice, BookingSub.OFFICE)
        wireSubTabJump(subTabBooking, BookingSub.BOOKING)
        wireSubTabJump(subTabCharges, BookingSub.CHARGES)
        wireSubTabJump(subTabPayment, BookingSub.PAYMENT)
        wireSubTabJump(subTabStaff, BookingSub.STAFF)

        // Client-form date / dropdown pickers
        view?.findViewById<View>(R.id.rowFormTitle)?.setOnClickListener {
            picker("Select Title", listOf("Mr", "Mrs", "Ms", "Dr", "Prof")) { tvFormTitle?.text = it }
        }
        view?.findViewById<View>(R.id.rowFormDob)?.setOnClickListener { pickDate(tvFormDob) }
        view?.findViewById<View>(R.id.rowFormAnniversary)?.setOnClickListener { pickDate(tvFormAnniversary) }
        view?.findViewById<View>(R.id.rowFormNationality)?.setOnClickListener {
            picker("Select Nationality", listOf("Indian", "NRI", "Foreign National")) { tvFormNationality?.text = it }
        }

        // Profession dropdown. Matches the web Booking · Professional
        // form's three options exactly (Business / Salaried / Pension)
        // — the older Self-Employed / Other entries from mobile were
        // never accepted by the web's profession union and have been
        // removed. Uses an inline PopupMenu anchored to the row so the
        // panel drops down under the field (like the web's <select>)
        // instead of opening the generic SearchableSelectionDialog
        // bottom sheet — only ~3 choices, no search needed.
        view?.findViewById<View>(R.id.rowProfProfession)?.let { anchor ->
            anchor.setOnClickListener {
                val popup = android.widget.PopupMenu(requireContext(), anchor)
                listOf("Business", "Salaried", "Pension").forEachIndexed { idx, label ->
                    popup.menu.add(0, idx, idx, label)
                }
                popup.setOnMenuItemClickListener { menuItem ->
                    tvProfProfession?.text = menuItem.title
                    val salaried = menuItem.title.toString() == "Salaried"
                    groupProfDepartment?.visibility = if (salaried) View.VISIBLE else View.GONE
                    if (!salaried) {
                        tvProfDepartment?.text = ""
                        etProfOtherDepartment?.text?.clear()
                        groupProfOtherDepartment?.visibility = View.GONE
                    }
                    scheduleDraftPushIfActive()
                    true
                }
                popup.show()
            }
        }
        view?.findViewById<View>(R.id.rowProfDepartment)?.setOnClickListener {
            picker(
                "Select Department",
                listOf("Admin", "Sales", "HR", "Software Developer", "Other"),
            ) {
                tvProfDepartment?.text = it
                val other = it == "Other"
                groupProfOtherDepartment?.visibility = if (other) View.VISIBLE else View.GONE
                if (!other) etProfOtherDepartment?.text?.clear()
            }
        }

        // Booking sub-tab pickers.
        //
        // Each list mirrors the web's option set in
        // `app/marketing/bookings/new/page.tsx` so the values the
        // mobile sends match what the backend booking-mutation
        // validator + downstream reports expect. Any drift here
        // shows up as either a validation reject ("X is required")
        // or — worse — a row that silently lands with a value no
        // other surface can filter on (a CP/SV-tab list of bookings
        // with bookingType="Direct" disappears from the web's
        // bookingType=NEW filter).
        view?.findViewById<View>(R.id.rowBookType)?.setOnClickListener {
            // Web: ["NEW", "CONVERSION", "EXCHANGE", "INTERNAL EXCHANGE"]
            picker(
                "Select Booking Type",
                listOf("NEW", "CONVERSION", "EXCHANGE", "INTERNAL EXCHANGE"),
            ) {
                val wasMappedInternalExchange = isMappedInternalExchange()
                clearBookingTypeSpecificState()
                tvBookType?.text = it
                refreshBookingTypeSections()
                // A mapped Internal Exchange skips the visit source (web parity).
                if (isMappedInternalExchange() != wasMappedInternalExchange) applyVisitSource()
            }
        }
        view?.findViewById<View>(R.id.rowBookConversionSource)?.setOnClickListener {
            bookConversionManualEntry = !bookConversionManualEntry
            refreshBookingTypeSections()
            scheduleDraftPushIfActive()
        }
        view?.findViewById<View>(R.id.rowBookExchangeSource)?.setOnClickListener {
            bookExchangeManualEntry = !bookExchangeManualEntry
            refreshBookingTypeSections()
            if (textOrNull(tvBookType?.text) == "INTERNAL EXCHANGE") applyVisitSource()
            scheduleDraftPushIfActive()
        }
        view?.findViewById<View>(R.id.rowBookExchangeLinkedProperty)?.setOnClickListener {
            val phone = textOrNull(etClientMobile?.text) ?: textOrNull(tvFormPhone?.text) ?: ""
            val digits = phone.filter { it.isDigit() }.takeLast(10)
            if (digits.length < 10) {
                toastSafe("Enter 10-digit client mobile first")
                return@setOnClickListener
            }
            if (exchangeSourceCandidates.isEmpty()) {
                loadExchangeSourceCandidates(digits) {
                    showExchangeLinkedPropertyPicker()
                }
            } else {
                showExchangeLinkedPropertyPicker()
            }
        }
        view?.findViewById<View>(R.id.rowBookExchangeInternalProject)?.setOnClickListener {
            val phone = textOrNull(etBookExchangeMobile?.text) ?: textOrNull(etClientMobile?.text) ?: textOrNull(tvFormPhone?.text) ?: ""
            val digits = phone.filter { it.isDigit() }.takeLast(10)
            if (digits.length < 10) {
                toastSafe("Enter 10-digit booked mobile first")
                return@setOnClickListener
            }
            if (internalExchangeCandidates.isEmpty()) {
                loadInternalExchangeCandidates(digits) {
                    showExchangeProjectPicker()
                }
            } else {
                showExchangeProjectPicker()
            }
        }

        view?.findViewById<View>(R.id.rowBookExchangeInternalPlot)?.setOnClickListener {
            val projName = textOrNull(tvBookExchangeInternalProject?.text)
            if (projName.isNullOrBlank() || projName == "Select old project") {
                toastSafe("Pick old project first")
                return@setOnClickListener
            }
            val plots = internalExchangeCandidates.filter { it.projectName.equals(projName, ignoreCase = true) }
            val options = plots.mapNotNull { it.plotNo?.trim() }.filter { it.isNotEmpty() }.distinct()
            if (options.isEmpty()) {
                toastSafe("No confirmed old plots found for $projName")
                return@setOnClickListener
            }
            picker("Select Old Plot", options) { selectedPlot ->
                tvBookExchangeInternalPlot?.text = selectedPlot
                val matched = plots.firstOrNull { it.plotNo?.equals(selectedPlot, ignoreCase = true) == true }
                if (matched != null) {
                    selectedExchangeCandidate = matched
                    etBookExchangeSourceBooking?.setText(matched.id)
                    matched.exchangeValue?.takeIf { it.isFinite() }?.let { valNum ->
                        val rounded = kotlin.math.round(valNum)
                        val str = if (kotlin.math.abs(valNum - rounded) < 0.01) rounded.toLong().toString()
                        else String.format(Locale.US, "%.2f", valNum)
                        etBookExchangeValue?.setText(str)
                    }
                    tvBookExchangeInternalStatus?.visibility = View.VISIBLE
                    tvBookExchangeInternalStatus?.text = "Exchanged Property: ${matched.bookingRefNo ?: matched.id} — ${matched.projectName} / Plot ${matched.plotNo}"
                    updateExchangePropertySummary()
                }
            }
        }

        etBookExchangeMobile?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val phone = s?.toString()?.filter { it.isDigit() }?.takeLast(10).orEmpty()
                if (phone.length == 10 && textOrNull(tvBookType?.text) == "INTERNAL EXCHANGE") {
                    loadInternalExchangeCandidates(phone)
                }
            }
        })
        etBookExchangeValue?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateExchangeBalance()
        })
        view?.findViewById<View>(R.id.rowBookSource)?.setOnClickListener {
            if (isClientSourceLocked()) return@setOnClickListener
            // Web parity: the server list (project campaigns included), else
            // the static list plus "Client Place (CP)".
            loadClientSourceOptions {
                picker(
                    "Select Client Source",
                    BookingSourceRules.clientSourceOptions(
                        bookingClientSourceOptions,
                        textOrNull(tvBookSource?.text),
                    ),
                ) {
                    bookingSourcePrefill.markEdited(SOURCE_KEY_CLIENT_SOURCE, it)
                    tvBookSource?.text = it
                }
            }
        }
        view?.findViewById<View>(R.id.rowBookDate)?.setOnClickListener {
            // Web parity: today back to 7 days; super admins may go further back.
            val now = System.currentTimeMillis()
            pickDate(
                tvBookDate,
                maxDateMillis = now,
                minDateMillis = if (canBackdateBookingFreely()) null else now - BOOKING_DATE_BACK_DAYS * DAY_MILLIS,
            ) {
                loadBookingPlotPrefill(force = true)
                // The payment windows are anchored to the booking date —
                // snap any now-out-of-window scheduled dates back in.
                clampPaymentDatesToPlan()
            }
        }
        view?.findViewById<View>(R.id.rowBookProject)?.setOnClickListener {
            pickBookingProject()
        }
        view?.findViewById<View>(R.id.rowBookPlot)?.setOnClickListener {
            pickBookingUnit()
        }
        view?.findViewById<View>(R.id.rowBookProperty)?.setOnClickListener {
            // Web: ["Plot", "Apartment", "Villa", "Commercial"] —
            // mobile was missing "Commercial".
            picker(
                "Select Property Type",
                listOf("Plot", "Apartment", "Villa", "Commercial"),
            ) { tvBookProperty?.text = it }
        }
        view?.findViewById<View>(R.id.rowBookMode)?.setOnClickListener {
            picker(
                "Select Advance Booking Payment",
                listOf("CASH", "UPI", "NEFT", "RTGS", "CHEQUE", "DD"),
            ) {
                tvBookMode?.text = it
                applyAdvancePaymentVisibility()
            }
        }
        view?.findViewById<View>(R.id.rowBookVisitYes)?.setOnClickListener {
            bookIsAgainstVisit = YesNo.YES
            refreshBookingRadios()
            groupBookSiteVisit?.visibility = View.VISIBLE
            refreshVisitSourceLookups()
        }
        view?.findViewById<View>(R.id.rowBookVisitNo)?.setOnClickListener {
            bookIsAgainstVisit = YesNo.NO
            refreshBookingRadios()
            groupBookSiteVisit?.visibility = View.GONE
            refreshVisitSourceLookups()
        }
        view?.findViewById<View>(R.id.rowBookDuplicate)?.setOnClickListener {
            bookDuplicate = !bookDuplicate
            ivBookDuplicate?.setImageResource(
                if (bookDuplicate) R.drawable.ic_outcome_radio_on else R.drawable.ic_outcome_radio_off
            )
        }

        // Charges picker
        view?.findViewById<View>(R.id.rowChargePromoTnc)?.setOnClickListener {
            picker(
                "Select Terms & Conditions",
                listOf(
                    "Registration within 7 days",
                    "Registration within 15 days",
                    "Registration within 30 days",
                ),
            ) {
                tvChargePromoTnc?.text = it
                etChargeOfferValidity?.setText(it.filter(Char::isDigit))
            }
        }

        // Payment toggles + pickers
        view?.findViewById<View>(R.id.rowPayGstApplicable)?.setOnClickListener {
            payGstApplicable = !payGstApplicable
            ivPayGstApplicable?.setImageResource(
                if (payGstApplicable) R.drawable.ic_outcome_checkbox_checked
                else R.drawable.ic_outcome_checkbox_empty
            )
            recomputeBookingFinanceDerivedFields()
            scheduleDraftPushIfActive()
        }
        view?.findViewById<View>(R.id.rowPayOtherApplicable)?.setOnClickListener {
            payOtherApplicable = !payOtherApplicable
            ivPayOtherApplicable?.setImageResource(
                if (payOtherApplicable) R.drawable.ic_outcome_checkbox_checked
                else R.drawable.ic_outcome_checkbox_empty
            )
            recomputeBookingFinanceDerivedFields()
            scheduleDraftPushIfActive()
        }
        rowPayLoanBank?.setOnClickListener { pickLoanBank() }
        rowPayLoanBranch?.setOnClickListener { pickLoanBranch() }
        view?.findViewById<View>(R.id.rowPayPaymentMode)?.setOnClickListener {
            // Customer Payment Category — matches the web Booking
            // form's A/B/C union exactly. Selecting "B - Loan
            // Customer" reveals the conditional Loan Amount Required
            // field below; A and C hide it (and any value typed there
            // is dropped on submit since loanAmountRequested is only
            // emitted for B). The on-submit body parses the first
            // char of this label to send "A"/"B"/"C" as
            // customerPaymentCategory and the full label as
            // paymentMode for backward-compat with what older mobile
            // builds wrote.
            picker(
                "Select Customer Payment Category",
                listOf(
                    "A - Self Finance / Hand Cash",
                    "B - Loan Customer",
                    "C - EMI",
                ),
            ) {
                tvPayPaymentMode?.text = it
                applyLoanAmountVisibility()
                recomputeBookingFinanceDerivedFields()
            }
        }
        view?.findViewById<View>(R.id.rowPayPlan)?.setOnClickListener {
            // Payment Plan — mirrors the web Balance Payment Schedule
            // select: Regular/Flexi always, Special only when the selected
            // project has specialPaymentEnabled (project row or plot
            // prefill). Flexi keeps mapping to the freePayment flag the
            // backend already understands.
            // If the trimmed project row left the Special gate unknown and
            // the background resolve hasn't landed yet, kick it again so
            // the next open reflects the real flag.
            if (!specialPaymentAllowed() && bookingProject?.specialPaymentEnabled == null) {
                resolveProjectSpecialPaymentFlag(bookingProject?.id)
            }
            picker("Select Payment Plan", paymentPlanOptions()) {
                payPlan = planFromLabel(it)
                tvPayPlan?.text = it
                clampPaymentDatesToPlan()
            }
        }
        // Web parity on date windows: allotment uses the project's configured
        // limit; later installments use project/Flexi or plan windows.
        view?.findViewById<View>(R.id.rowPayAllotDate)?.setOnClickListener {
            pickDate(tvPayAllotDate, maxDateMillis = paymentDateLimitMillis(allotmentDueDays()))
        }
        view?.findViewById<View>(R.id.rowPay2Date)?.setOnClickListener {
            pickDate(tvPay2Date, maxDateMillis = paymentDateLimitMillis(scheduledPaymentMaxDays()))
        }
        view?.findViewById<View>(R.id.rowPay3Date)?.setOnClickListener {
            pickDate(tvPay3Date, maxDateMillis = paymentDateLimitMillis(scheduledPaymentMaxDays()))
        }
        view?.findViewById<View>(R.id.rowPay4Date)?.setOnClickListener {
            pickDate(tvPay4Date, maxDateMillis = paymentDateLimitMillis(scheduledPaymentMaxDays()))
        }
        view?.findViewById<View>(R.id.rowPayPrefReg)?.setOnClickListener { pickDate(tvPayPrefReg) }
        view?.findViewById<View>(R.id.rowPayInstrumentDate)?.setOnClickListener {
            pickDate(tvPayInstrumentDate)
        }
        btnPayProofUpload?.setOnUploadClickListener {
            chooseBookingDocument(BookingDocumentKind.ADVANCE_PROOF)
        }

        // Staff pickers + radio
        view?.findViewById<View>(R.id.rowStaffAvp)?.setOnClickListener {
            pickBookingStaff("Select AVP", "avp") {
                setOriginalStaff(BookingSourceRules.OriginalStaffRole.AVP, it, manual = true)
            }
        }
        view?.findViewById<View>(R.id.rowStaffGm)?.setOnClickListener {
            pickBookingStaff("Select GM", "gm") {
                setOriginalStaff(BookingSourceRules.OriginalStaffRole.GM, it, manual = true)
            }
        }
        view?.findViewById<View>(R.id.rowStaffSm)?.setOnClickListener {
            pickBookingStaff("Select Senior Manager", "seniorManager") {
                setOriginalStaff(BookingSourceRules.OriginalStaffRole.SENIOR_MANAGER, it, manual = true)
            }
        }
        view?.findViewById<View>(R.id.rowStaffBdo)?.setOnClickListener {
            pickBookingStaff("Select BDO", "bdo") {
                setOriginalStaff(BookingSourceRules.OriginalStaffRole.BDO, it, manual = true)
            }
        }
        view?.findViewById<View>(R.id.rowStaffTelecaller)?.setOnClickListener {
            pickBookingStaff("Select Telecaller", "telecaller") {
                setOriginalStaff(BookingSourceRules.OriginalStaffRole.TELECALLER, it, manual = true)
            }
        }
        // Discount Approved By is a STAFF picker (web sends the staff _id), not a
        // free-text name. Make the field a tap-to-pick display + store the staff.
        etChargeDiscountApprovedBy?.isFocusable = false
        etChargeDiscountApprovedBy?.isFocusableInTouchMode = false
        view?.findViewById<View>(R.id.rowChargeDiscountApprovedBy)?.setOnClickListener {
            pickBookingStaff("Select Approver", "discount") {
                bookingStaffDiscount = it
                etChargeDiscountApprovedBy?.setText(it.name ?: "Selected")
            }
        }
        view?.findViewById<View>(R.id.rowStaffDocPrep)?.setOnClickListener {
            picker(
                "Document Language",
                listOf("English", "Kannada", "Tamil", "Telugu", "Hindi"),
            ) { tvStaffDocPrep?.text = it }
        }
        val relations = listOf(
            "Father", "Mother", "Spouse", "Brother", "Sister", "Son", "Daughter",
            "Friend", "Colleague", "Neighbour", "Relative", "Other",
        )
        view?.findViewById<View>(R.id.rowStaffRefRelation1)?.setOnClickListener {
            picker("Reference Relation 1", relations) { etStaffRefProf1?.setText(it) }
        }
        view?.findViewById<View>(R.id.rowStaffRefRelation2)?.setOnClickListener {
            picker("Reference Relation 2", relations) { etStaffRefProf2?.setText(it) }
        }
        btnStaffAadhaarUpload?.setOnUploadClickListener {
            chooseBookingDocument(BookingDocumentKind.AADHAAR)
        }
        btnStaffAadhaarBackUpload?.setOnUploadClickListener {
            chooseBookingDocument(BookingDocumentKind.AADHAAR_BACK)
        }
        btnStaffPanUpload?.setOnUploadClickListener {
            chooseBookingDocument(BookingDocumentKind.PAN)
        }
        btnStaffCefFrontUpload?.setOnUploadClickListener {
            chooseBookingDocument(BookingDocumentKind.CEF_FRONT)
        }
        btnStaffCefBackUpload?.setOnUploadClickListener {
            chooseBookingDocument(BookingDocumentKind.CEF_BACK)
        }
        view?.findViewById<View>(R.id.rowStaffSaveDraft)?.setOnClickListener {
            staffSaveAs = SaveAs.DRAFT; refreshStaffSaveRadios()
        }
        view?.findViewById<View>(R.id.rowStaffSaveConfirmed)?.setOnClickListener {
            staffSaveAs = SaveAs.CONFIRMED; refreshStaffSaveRadios()
        }

        // Top-level chrome — Edit button was removed from the layout.
        btnSubmit?.setOnClickListener { onCtaTap() }

        // ---- Site Visit interactions ----
        view?.findViewById<View>(R.id.rowSvProject)?.setOnClickListener { pickSvProject() }
        view?.findViewById<View>(R.id.rowSvDate)?.setOnClickListener { pickDate(tvSvDate, minDateMillis = System.currentTimeMillis()) }
        view?.findViewById<View>(R.id.rowSvTime)?.setOnClickListener { pickTime(tvSvTime) }
        view?.findViewById<View>(R.id.rowSvPickupTime)?.setOnClickListener { pickTime(tvSvPickupTime) }

        view?.findViewById<View>(R.id.rowSvIncharge)?.setOnClickListener {
            pickSvStaff("Select Site Incharge") {
                svIncharge = it
                tvSvIncharge?.text = it.name ?: "Selected"
                autoFillSvHierarchyFrom(it, SvHierarchyLevel.INCHARGE)
            }
        }
        view?.findViewById<View>(R.id.rowSvHod)?.setOnClickListener {
            pickSvStaff("Select HOD") {
                svHod = it
                tvSvHod?.text = it.name ?: "Selected"
                autoFillSvHierarchyFrom(it, SvHierarchyLevel.HOD)
            }
        }
        view?.findViewById<View>(R.id.rowSvAvp)?.setOnClickListener {
            pickSvStaff("Select AVP") {
                svAvp = it
                tvSvAvp?.text = it.name ?: "Selected"
                autoFillSvHierarchyFrom(it, SvHierarchyLevel.AVP)
            }
        }
        view?.findViewById<View>(R.id.rowSvGm)?.setOnClickListener {
            pickSvStaff("Select GM") {
                svGm = it
                tvSvGm?.text = it.name ?: "Selected"
                autoFillSvHierarchyFrom(it, SvHierarchyLevel.GM)
            }
        }
        view?.findViewById<View>(R.id.rowSvSm)?.setOnClickListener {
            // SM is the top of the chain — nothing above to auto-fill.
            pickSvStaff("Select Senior Manager") {
                svSm = it
                tvSvSm?.text = it.name ?: "Selected"
            }
        }

        btnSvTravelOwn?.setOnClickListener { setTravelMode("own_vehicle") }
        btnSvTravelCab?.setOnClickListener { setTravelMode("cab") }
        btnSvPickupMap?.setOnClickListener {
            val sheet = com.manjugroups.m_connect.ui.common.MapPinDropBottomSheet
                .newInstance(svPickupLat, svPickupLng)
            sheet.setListener { result ->
                svPickupLat = result.lat
                svPickupLng = result.lng
                svPickupMapsLink = result.googleMapsLink
                etSvPickupAddress?.setText(result.address)
                tvSvPickupPin?.apply {
                    text = "Pinned: ${result.address.ifBlank { result.googleMapsLink }}"
                    visibility = View.VISIBLE
                }
            }
            sheet.showOnce(parentFragmentManager, "sv_pickup_map_pin")
        }

        // Each keystroke in the visitor count rebuilds the visitor card list.
        etSvVisitorCount?.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderVisitorRows(s?.toString()?.toIntOrNull() ?: 0)
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })

        // Postpone tab no longer has interactive rows — the layout is a
        // pure checkbox list (matching the web's Postpone dialog) plus
        // a notes textarea. The previous Date & Time picker for a
        // follow-up was dropped because the web equivalent doesn't
        // carry one; the office tracks rescheduling from the
        // approval/timeline view, not from the field-staff sheet.
    }

    private fun refreshBookingRadios() {
        ivBookVisitYes?.setImageResource(
            if (bookIsAgainstVisit == YesNo.YES) R.drawable.ic_outcome_radio_on
            else R.drawable.ic_outcome_radio_off
        )
        ivBookVisitNo?.setImageResource(
            if (bookIsAgainstVisit == YesNo.NO) R.drawable.ic_outcome_radio_on
            else R.drawable.ic_outcome_radio_off
        )
        groupBookSiteVisit?.visibility =
            if (bookIsAgainstVisit == YesNo.YES) View.VISIBLE else View.GONE
    }

    private fun refreshBookingTypeSections() {
        val type = textOrNull(tvBookType?.text).orEmpty()
        val isConversion = type == "CONVERSION"
        val isExchange = type == "EXCHANGE" || type == "INTERNAL EXCHANGE"
        groupBookConversion?.visibility = if (isConversion) View.VISIBLE else View.GONE
        groupBookExchange?.visibility = if (isExchange) View.VISIBLE else View.GONE

        tvBookConversionSource?.text = if (bookConversionManualEntry) {
            "Manual previous booking entry"
        } else {
            "Linked previous booking"
        }
        groupBookConversionManual?.visibility = if (isConversion) View.VISIBLE else View.GONE
        groupBookConversionLinked?.visibility = View.GONE
        groupBookConversionNotes?.visibility = if (isConversion && bookConversionManualEntry) View.VISIBLE else View.GONE

        etBookConversionProject?.isEnabled = bookConversionManualEntry
        etBookConversionPlot?.isEnabled = bookConversionManualEntry
        etBookConversionCredit?.isEnabled = bookConversionManualEntry
        etBookConversionNotes?.isEnabled = bookConversionManualEntry

        val ivBookConversionSource = view?.findViewById<ImageView>(R.id.ivBookConversionSource)
        ivBookConversionSource?.setImageResource(
            if (bookConversionManualEntry) R.drawable.ic_outcome_checkbox_empty
            else R.drawable.ic_outcome_checkbox_checked
        )

        if (isConversion && !bookConversionManualEntry) {
            val phone = textOrNull(etClientMobile?.text) ?: textOrNull(tvFormPhone?.text) ?: ""
            val digits = phone.filter { it.isDigit() }.takeLast(10)
            if (digits.length == 10) {
                loadConversionPrefill(digits)
            }
        } else {
            tvConversionPrefillStatus?.visibility = View.GONE
        }

        tvBookExchangeSource?.text = if (bookExchangeManualEntry) {
            "Manual old property entry"
        } else {
            "Linked old property"
        }
        val ivBookExchangeSource = view?.findViewById<ImageView>(R.id.ivBookExchangeSource)
        ivBookExchangeSource?.setImageResource(
            if (bookExchangeManualEntry) R.drawable.ic_outcome_checkbox_empty
            else R.drawable.ic_outcome_checkbox_checked
        )

        groupBookExchangeManual?.visibility =
            if (isExchange && bookExchangeManualEntry) View.VISIBLE else View.GONE
        groupBookExchangeLinkedInternal?.visibility =
            if (type == "INTERNAL EXCHANGE" && !bookExchangeManualEntry) View.VISIBLE else View.GONE
        groupBookExchangeLinked?.visibility =
            if (type == "EXCHANGE" && !bookExchangeManualEntry) View.VISIBLE else View.GONE
        groupBookExchangeValue?.visibility =
            if (bookExchangeManualEntry) View.VISIBLE else View.GONE
        lblBookExchangeValue?.text = if (type == "EXCHANGE") "Exchange Value *" else "Exchange Value"
        tvBookExchangeBalance?.visibility = if (type == "EXCHANGE") View.VISIBLE else View.GONE

        if (type == "EXCHANGE" && !bookExchangeManualEntry) {
            val phone = textOrNull(etClientMobile?.text) ?: textOrNull(tvFormPhone?.text) ?: ""
            val digits = phone.filter { it.isDigit() }.takeLast(10)
            if (digits.length == 10) {
                loadExchangeSourceCandidates(digits)
            }
        } else if (type == "INTERNAL EXCHANGE" && !bookExchangeManualEntry) {
            val phone = textOrNull(etBookExchangeMobile?.text) ?: textOrNull(etClientMobile?.text) ?: textOrNull(tvFormPhone?.text) ?: ""
            val digits = phone.filter { it.isDigit() }.takeLast(10)
            if (etBookExchangeMobile?.text.isNullOrBlank() && digits.length == 10) {
                etBookExchangeMobile?.setText(digits)
            }
            if (digits.length == 10) {
                loadInternalExchangeCandidates(digits)
            }
        }
        updateExchangeBalance()
    }

    private fun clearBookingTypeSpecificState() {
        bookConversionManualEntry = false
        listOf(
            etBookConversionProject,
            etBookConversionPlot,
            etBookConversionCredit,
            etBookConversionNotes,
            etBookConversionSourceBooking,
            etBookExchangeProject,
            etBookExchangePlot,
            etBookExchangeExtent,
            etBookExchangeLookupProject,
            etBookExchangeLookupPlot,
            etBookExchangeMobile,
            etBookExchangeSourceBooking,
            etBookExchangeValue,
            etBookExchangeNotes,
        ).forEach { it?.text?.clear() }
        bookExchangeManualEntry = false
        selectedExchangeCandidate = null
        exchangeSourceCandidates = emptyList()
        internalExchangeCandidates = emptyList()
        tvBookExchangeLinkedProperty?.text = "Select exchanged property"
        tvBookExchangeInternalProject?.text = "Select old project"
        tvBookExchangeInternalPlot?.text = "Select old plot"
        tvBookExchangeInternalStatus?.visibility = View.GONE
        cardBookExchangeSummary?.visibility = View.GONE
        tvConversionPrefillStatus?.visibility = View.GONE
    }

    private fun loadConversionPrefill(phone: String) {
        if (phone.length < 10) return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = api.getBookingConversionPrefill(session.bearerToken, phone)
                if (!isAdded) return@launch
                if (resp.success && resp.prefill != null) {
                    val prefill = resp.prefill
                    isUpdatingFields = true
                    try {
                        etBookConversionProject?.setText(prefill.previousProject.orEmpty())
                        etBookConversionPlot?.setText(prefill.previousPlot.orEmpty())
                        prefill.totalAmountPaid?.takeIf { it.isFinite() }?.let { credit ->
                            val rounded = kotlin.math.round(credit)
                            val str = if (kotlin.math.abs(credit - rounded) < 0.01) rounded.toLong().toString()
                            else String.format(Locale.US, "%.2f", credit)
                            etBookConversionCredit?.setText(str)
                        }
                    } finally {
                        isUpdatingFields = false
                    }
                    tvConversionPrefillStatus?.visibility = View.VISIBLE
                    tvConversionPrefillStatus?.text = "Previous booking details auto-filled"
                } else {
                    tvConversionPrefillStatus?.visibility = View.GONE
                }
            } catch (e: Exception) {
                Log.e("BookingConversion", "Failed to load conversion prefill", e)
                if (isAdded) tvConversionPrefillStatus?.visibility = View.GONE
            }
        }
    }

    private fun loadInternalExchangeCandidates(phone: String, onDone: (() -> Unit)? = null) {
        if (phone.length < 10) return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = api.listBookingExchangeSourceCandidates(session.bearerToken, phone)
                if (!isAdded) return@launch
                if (resp.success && !resp.bookings.isNullOrEmpty()) {
                    internalExchangeCandidates = resp.bookings
                    onDone?.invoke()
                } else {
                    internalExchangeCandidates = emptyList()
                    if (isAdded && onDone != null) {
                        toastSafe(resp.error ?: "No confirmed booking matches this mobile")
                    }
                }
            } catch (e: Exception) {
                Log.e("Exchange", "Failed to load exchange candidates", e)
            }
        }
    }

    private fun showExchangeProjectPicker() {
        val projects = internalExchangeCandidates.mapNotNull { it.projectName?.trim() }.filter { it.isNotEmpty() }.distinct()
        if (projects.isEmpty()) {
            toastSafe("No confirmed old projects found for this mobile")
            return
        }
        picker("Select Old Project", projects) { selectedProj ->
            tvBookExchangeInternalProject?.text = selectedProj
            tvBookExchangeInternalPlot?.text = "Select old plot"
            tvBookExchangeInternalStatus?.visibility = View.GONE
        }
    }

    private fun loadExchangeSourceCandidates(phone: String, onDone: (() -> Unit)? = null) {
        if (phone.length < 10) return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = api.listBookingExchangeSourceCandidates(session.bearerToken, phone)
                if (!isAdded) return@launch
                if (resp.success && !resp.bookings.isNullOrEmpty()) {
                    exchangeSourceCandidates = resp.bookings
                    onDone?.invoke()
                } else {
                    exchangeSourceCandidates = emptyList()
                    if (isAdded && onDone != null) {
                        toastSafe(resp.error ?: "No confirmed property found for this mobile")
                    }
                }
            } catch (e: Exception) {
                Log.e("Exchange", "Failed to load exchange candidates", e)
            }
        }
    }

    private fun showExchangeLinkedPropertyPicker() {
        if (exchangeSourceCandidates.isEmpty()) {
            toastSafe("No confirmed property found for this mobile")
            return
        }
        val options = exchangeSourceCandidates.map { "${it.projectName ?: "Project"} / Plot ${it.plotNo ?: "—"}" }
        picker("Select Exchanged Property", options) { selectedText ->
            val idx = options.indexOf(selectedText)
            if (idx in exchangeSourceCandidates.indices) {
                val candidate = exchangeSourceCandidates[idx]
                selectedExchangeCandidate = candidate
                tvBookExchangeLinkedProperty?.text = selectedText
                etBookExchangeSourceBooking?.setText(candidate.id)
                candidate.exchangeValue?.takeIf { it.isFinite() }?.let { valNum ->
                    val rounded = kotlin.math.round(valNum)
                    val str = if (kotlin.math.abs(valNum - rounded) < 0.01) rounded.toLong().toString()
                    else String.format(Locale.US, "%.2f", valNum)
                    etBookExchangeValue?.setText(str)
                }
                updateExchangeBalance()
                updateExchangePropertySummary()
            }
        }
    }

    private fun updateExchangeBalance() {
        try {
            if (textOrNull(tvBookType?.text) != "EXCHANGE") return
            val total = calculatedGrossTotalPayableAmount() ?: 0.0
            val exchange = numberOrNull(etBookExchangeValue?.text) ?: 0.0
            val balance = (total - exchange).coerceAtLeast(0.0)
            tvBookExchangeBalance?.text = if (balance.isFinite()) {
                String.format(Locale.US, "Balance Payable: ₹%,.0f", balance)
            } else {
                "Balance Payable: ₹0"
            }
            updateExchangePropertySummary()
        } catch (e: Exception) {
            Log.e("BookingPlot", "Error in updateExchangeBalance", e)
        }
    }

    private fun updateExchangePropertySummary() {
        val type = textOrNull(tvBookType?.text).orEmpty()
        val candidate = selectedExchangeCandidate

        if (candidate != null) {
            if (type == "INTERNAL EXCHANGE") {
                tvBookSummaryLabel1?.text = "Booking"
                tvBookSummaryValue1?.text = candidate.bookingRefNo ?: candidate.id
                tvBookSummaryLabel2?.text = "Customer"
                tvBookSummaryValue2?.text = candidate.clientName ?: "—"
                tvBookSummaryLabel3?.text = "Property"
                tvBookSummaryValue3?.text = "${candidate.projectName ?: "Project"} / ${candidate.plotNo ?: "Plot"}"
                tvBookSummaryLabel4?.text = "Original Booking Date"
                tvBookSummaryValue4?.text = candidate.bookingDate ?: "—"
                cardBookExchangeSummary?.visibility = View.VISIBLE
                return
            } else if (type == "EXCHANGE") {
                tvBookSummaryLabel1?.text = "Project Name"
                tvBookSummaryValue1?.text = candidate.projectName ?: "—"
                tvBookSummaryLabel2?.text = "Plot Number"
                tvBookSummaryValue2?.text = candidate.plotNo ?: "—"
                tvBookSummaryLabel3?.text = "Extent (Sq. Ft. / Acres)"
                tvBookSummaryValue3?.text = formatExchangeExtent(candidate.extentSqft)
                tvBookSummaryLabel4?.text = "Exchange Value"
                tvBookSummaryValue4?.text = formatExchangeRupees(candidate.exchangeValue)
                cardBookExchangeSummary?.visibility = View.VISIBLE
                return
            }
        }

        if (type == "EXCHANGE" && bookExchangeManualEntry) {
            val projName = textOrNull(etBookExchangeProject?.text)
            val plotNo = textOrNull(etBookExchangePlot?.text)
            val extentVal = numberOrNull(etBookExchangeExtent?.text)
            val valueNum = numberOrNull(etBookExchangeValue?.text)

            if (!projName.isNullOrBlank() || !plotNo.isNullOrBlank() || extentVal != null || valueNum != null) {
                tvBookSummaryLabel1?.text = "Project Name"
                tvBookSummaryValue1?.text = projName ?: "—"
                tvBookSummaryLabel2?.text = "Plot Number"
                tvBookSummaryValue2?.text = plotNo ?: "—"
                tvBookSummaryLabel3?.text = "Extent (Sq. Ft. / Acres)"
                tvBookSummaryValue3?.text = formatExchangeExtent(extentVal)
                tvBookSummaryLabel4?.text = "Exchange Value"
                tvBookSummaryValue4?.text = formatExchangeRupees(valueNum)
                cardBookExchangeSummary?.visibility = View.VISIBLE
                return
            }
        }

        cardBookExchangeSummary?.visibility = View.GONE
    }

    private fun formatExchangeExtent(extent: Double?): String {
        if (extent == null || extent <= 0) return "—"
        val acres = extent / 43560.0
        val extentStr = if (extent % 1.0 == 0.0) String.format(Locale.US, "%,.0f", extent) else String.format(Locale.US, "%,.2f", extent)
        val acresStr = String.format(Locale.US, "%.3f", acres)
        return "$extentStr / $acresStr"
    }

    private fun formatExchangeRupees(value: Double?): String {
        if (value == null || value <= 0) return "₹0"
        return String.format(Locale.US, "₹%,.0f", value)
    }

    private fun calculatedGrossTotalPayableAmount(): Double? {
        val bookingCost = numberOrNull(etChargeBookingCost?.text) ?: return null
        val agreed = (bookingCost - (numberOrNull(etChargeSpecialConsideration?.text) ?: 0.0))
            .coerceAtLeast(0.0)
        val total = agreed +
            (numberOrNull(etPayRegCharges?.text) ?: 0.0) +
            (if (payGstApplicable) numberOrNull(etPayGstAmount?.text) ?: 0.0 else 0.0) +
            (numberOrNull(etPayDocCharges?.text) ?: 0.0) +
            (numberOrNull(etPayPattaCharges?.text) ?: 0.0) +
            (if (payOtherApplicable) numberOrNull(etPayOtherCharges?.text) ?: 0.0 else 0.0)
        return if (total.isFinite()) total else null
    }

    private data class BookingFinanceSnapshot(
        val agreedAmount: Double,
        val grossTotal: Double,
        val exchangeBalance: Double,
        val totalPayable: Double,
        val bankLoan: Double,
        val conversionCredit: Double,
        val payable: BookingCalc.PayableChain,
    )

    /** One calculation source for the app form, matching booking-new-page.tsx. */
    private fun bookingFinanceSnapshot(): BookingFinanceSnapshot {
        val bookingType = textOrNull(tvBookType?.text)
        val bookingCost = numberOrNull(etChargeBookingCost?.text) ?: 0.0
        val special = numberOrNull(etChargeSpecialConsideration?.text) ?: 0.0
        val agreed = (bookingCost - special).coerceAtLeast(0.0)
        val gross = BookingCalc.grossTotalPayable(
            agreed,
            numberOrNull(etPayRegCharges?.text) ?: 0.0,
            payGstApplicable,
            numberOrNull(etPayGstAmount?.text) ?: 0.0,
            numberOrNull(etPayDocCharges?.text) ?: 0.0,
            numberOrNull(etPayPattaCharges?.text) ?: 0.0,
            payOtherApplicable,
            numberOrNull(etPayOtherCharges?.text) ?: 0.0,
        )
        val exchangeBalance = BookingCalc.exchangeBalancePayable(
            gross,
            numberOrNull(etBookExchangeValue?.text) ?: 0.0,
        )
        val total = BookingCalc.totalPayable(bookingType, gross, exchangeBalance)
        val category = parseCustomerPaymentCategory(tvPayPaymentMode?.text)
        val bankLoan = BookingCalc.bankLoanAmount(
            category,
            numberOrNull(etPayLoanAmount?.text) ?: 0.0,
        )
        val conversionCredit = if (bookingType == "CONVERSION") {
            numberOrNull(etBookConversionCredit?.text) ?: 0.0
        } else {
            0.0
        }
        val payable = BookingCalc.payableChain(
            total,
            bankLoan,
            numberOrNull(etPayAdvanceAmount?.text) ?: 0.0,
            conversionCredit,
        )
        return BookingFinanceSnapshot(
            agreed,
            gross,
            exchangeBalance,
            total,
            bankLoan,
            conversionCredit,
            payable,
        )
    }

    private fun refreshPaymentToggles() {
        ivPayGstApplicable?.setImageResource(
            if (payGstApplicable) R.drawable.ic_outcome_checkbox_checked
            else R.drawable.ic_outcome_checkbox_empty
        )
        ivPayOtherApplicable?.setImageResource(
            if (payOtherApplicable) R.drawable.ic_outcome_checkbox_checked
            else R.drawable.ic_outcome_checkbox_empty
        )
        tvPayPlan?.text = planLabel(payPlan)
    }

    private fun refreshStaffSaveRadios() {
        ivStaffSaveDraft?.setImageResource(
            if (staffSaveAs == SaveAs.DRAFT) R.drawable.ic_outcome_radio_on
            else R.drawable.ic_outcome_radio_off
        )
        ivStaffSaveConfirmed?.setImageResource(
            if (staffSaveAs == SaveAs.CONFIRMED) R.drawable.ic_outcome_radio_on
            else R.drawable.ic_outcome_radio_off
        )
    }

    // ---- State transitions ---------------------------------------------
    private fun switchOutcome(o: Outcome) {
        activeOutcome = o
        // The user explicitly picked an outcome type — leave the chooser and
        // reveal the corresponding form (#80).
        outcomeChosen = true
        // Header shows the chosen outcome's name (the top tabs are hidden now).
        setOutcomeHeader(o)
        if (o == Outcome.BOOKING) {
            bookingSub = BookingSub.CLIENT
            // Switching back to Booking from another outcome resets
            // the visited-watermark — the user starts at CLIENT and
            // must Next-through again.
            maxVisitedBookingSub = BookingSub.CLIENT
            // This CP is already tied to a specific client — skip the
            // "enter mobile number" step and open the client details form
            // pre-filled from the CP's known contact. Falls back to the
            // find-mobile step only when we have no phone yet (e.g. the
            // detail hasn't loaded, or a manual CP with no contact).
            val cpPhone = bookingMobileNumber(cpClientPhone)
            if (!isStandaloneBookingMode && cpPhone != null) {
                bookingStep = BookingStep.CLIENT_FORM
                prefillBookingClientFromCp(cpPhone)
            } else {
                bookingStep = if (isStandaloneBookingMode) BookingStep.CLIENT_FORM
                    else BookingStep.FIND_MOBILE
            }
        }
        renderState()
    }

    /** Header title/subtitle for the chosen outcome (replaces the hidden top
     *  tabs). Standalone booking + locked-SV set their own headers and never
     *  route through here, so their titles are preserved. */
    private fun setOutcomeHeader(o: Outcome) {
        val (title, subtitle) = when (o) {
            Outcome.BOOKING -> "Booking" to "Converted to booking"
            Outcome.SITE_VISIT -> "Site Visit" to "Site visit details"
            Outcome.POSTPONE ->
                if (isSiteVisitMode) "Not Booking" to "Follow-up date and the reasons"
                else "Follow-up" to "Follow-up details"
            Outcome.NOT_INTERESTED -> "Not Interested" to "Client not interested"
        }
        view?.findViewById<TextView>(R.id.tvOutcomeTitle)?.text = title
        view?.findViewById<TextView>(R.id.tvOutcomeSubtitle)?.text =
            if (jointCtaMode == JOINT_CTA_COMPLETE && jointOutcomeSummary != null) {
                "$subtitle · Outcome owner submitted: $jointOutcomeSummary"
            } else subtitle
    }

    /** Open the Booking client form pre-filled for a CP already tied to a
     *  known client: seed the mobile field(s) and pull the rest from any
     *  existing lead/client record (same lookup the find-mobile Next runs). */
    private fun prefillBookingClientFromCp(phone: String) {
        val digits = bookingMobileNumber(phone) ?: return
        // Pre-arm the guard so the mobile field's TextWatcher doesn't ALSO fire
        // the lookup when we set the text — we run it once explicitly below.
        lastLookedUpBookingPhone = digits
        tvFormPhone?.text = digits
        etClientMobile?.setText(digits)
        cpClientName?.takeIf { it.isNotBlank() }?.let { name ->
            if (etFormName?.text?.toString()?.trim().isNullOrEmpty()) etFormName?.setText(name)
        }
        lookupAndPrefillClientByPhone(digits)
    }

    /**
     * Layout map booking (web parity): the customer typed on the plot or the
     * hold's customer fills the mobile and name, then the usual phone lookup
     * fills the rest. Never overwrites what the staff already typed.
     */
    private fun prefillBookingClientFromMap(phone: String?, name: String?) {
        if (!name.isNullOrBlank() && etFormName?.text?.toString()?.trim().isNullOrEmpty()) {
            etFormName?.setText(name.trim())
        }
        val digits = bookingMobileNumber(phone) ?: return
        if (!etClientMobile?.text?.toString()?.trim().isNullOrEmpty()) return
        lastLookedUpBookingPhone = digits
        tvFormPhone?.text = digits
        etClientMobile?.setText(digits)
        lookupAndPrefillClientByPhone(digits)
    }

    private fun bookingPropertyType(raw: String?): String? = BookingLayoutRules.propertyType(raw)

    /** Server rule (bookings.create): no future date; older than 7 days only for super admins. */
    private fun canBackdateBookingFreely(): Boolean =
        session.isAdmin || (session.role ?: "").trim().equals("super-admin", ignoreCase = true)

    private fun bookingDateError(): String? {
        if (textOrNull(tvBookType?.text) == "INTERNAL EXCHANGE") return null
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val oldest = if (canBackdateBookingFreely()) null else format.format(
            Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -BOOKING_DATE_BACK_DAYS.toInt()) }.time,
        )
        return BookingLayoutRules.bookingDateError(
            dateIso = dateTextForApi(tvBookDate?.text),
            todayIso = format.format(Calendar.getInstance().time),
            oldestAllowedIso = oldest,
        )
    }

    /** Loan customer (B) bank: the web form's list, or type a new one. */
    private fun pickLoanBank() {
        if (!isAdded) return
        viewLifecycleOwner.lifecycleScope.launch {
            if (loanBanksCache.isEmpty()) {
                loanBanksCache = runCatching { api.getLoanBanks(session.bearerToken) }
                    .getOrNull()?.takeIf { it.success }?.banks.orEmpty()
            }
            if (!isAdded) return@launch
            val options = loanBanksCache.map { bank ->
                SearchableOption(
                    item = bank.bankName,
                    title = bank.bankName,
                    subtitle = bank.branches.take(4).joinToString(", ").takeIf { it.isNotBlank() },
                )
            } + SearchableOption(item = TYPE_OWN_VALUE, title = "Other (type the bank name)")
            SearchableSelectionDialog.show(
                context = requireContext(),
                title = "Select bank",
                options = options,
                emptyMessage = "No banks found",
            ) { picked ->
                if (picked == TYPE_OWN_VALUE) {
                    promptLoanText("Bank name", tvPayLoanBank?.text?.toString()) { setLoanBank(it) }
                } else {
                    setLoanBank(picked)
                }
            }
        }
    }

    private fun setLoanBank(name: String) {
        if (tvPayLoanBank?.text?.toString() != name) tvPayLoanBranch?.text = ""
        tvPayLoanBank?.text = name
        scheduleDraftPushIfActive()
    }

    private fun pickLoanBranch() {
        if (!isAdded) return
        viewLifecycleOwner.lifecycleScope.launch {
            // A bank restored from a draft may be shown before the list loaded.
            if (loanBanksCache.isEmpty()) {
                loanBanksCache = runCatching { api.getLoanBanks(session.bearerToken) }
                    .getOrNull()?.takeIf { it.success }?.banks.orEmpty()
            }
            if (!isAdded) return@launch
            val bank = textOrNull(tvPayLoanBank?.text)
            val branches = loanBanksCache.firstOrNull { it.bankName == bank }?.branches.orEmpty()
            val options = branches.distinct().map { SearchableOption(item = it, title = it) } +
                SearchableOption(item = TYPE_OWN_VALUE, title = "Other (type the branch)")
            SearchableSelectionDialog.show(
                context = requireContext(),
                title = "Select branch",
                options = options,
                emptyMessage = "No branches found",
            ) { picked ->
                if (picked == TYPE_OWN_VALUE) {
                    promptLoanText("Bank branch", tvPayLoanBranch?.text?.toString()) {
                        tvPayLoanBranch?.text = it
                        scheduleDraftPushIfActive()
                    }
                } else {
                    tvPayLoanBranch?.text = picked
                    scheduleDraftPushIfActive()
                }
            }
        }
    }

    private fun promptLoanText(title: String, current: String?, onDone: (String) -> Unit) {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            setText(current.orEmpty())
            setSingleLine()
        }
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                input.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(onDone)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun switchBookingSub(sub: BookingSub) {
        bookingSub = sub
        if (!isStandaloneBookingMode && sub == BookingSub.CLIENT && bookingStep != BookingStep.CLIENT_FORM) {
            bookingStep = BookingStep.FIND_MOBILE
        }
        renderState()
    }

    /**
     * Single render entrypoint — flips top tabs, sub-tab pills, body
     * visibility, and the CTA label off the current state.
     */
    /**
     * #80: the outcome-type chooser. The 4 top tabs (Booking / Site visit /
     * Postpone / Not Interested) are the selector — none is pre-highlighted and
     * no form is shown until the user taps one (which flips [outcomeChosen] via
     * [switchOutcome]). Prevents the field staff from landing in the Booking
     * form by accident.
     */
    private fun renderOutcomeChooser() {
        styleOutcomeTab(tabBooking, active = false)
        styleOutcomeTab(tabSiteVisit, active = false)
        styleOutcomeTab(tabPostpone, active = false)
        styleOutcomeTab(tabNotInterested, active = false)
        subTabsScroll?.visibility = View.GONE
        listOf(
            bodyFindClient, bodyClientForm, bodyProfessional, bodyOffice, bodyBooking,
            bodyCharges, bodyPayment, groupBookingChargesAdvance, groupBookingPaymentSchedule,
            bodyStaff, bodySiteVisit, bodyPostpone, bodyNotInterested,
        ).forEach { it?.visibility = View.GONE }
        btnBack?.visibility = View.GONE
        btnClear?.visibility = View.GONE
        btnEdit?.visibility = View.GONE
        btnSubmit?.visibility = View.GONE
        (bodyComingSoon as? ViewGroup)?.let { g ->
            (g.getChildAt(1) as? TextView)?.text = "What happened with the client?"
            (g.getChildAt(2) as? TextView)?.text =
                "Choose an outcome above — Booking, Site visit, Follow-up, or Not Interested — to open its form."
        }
        bodyComingSoon?.visibility = View.VISIBLE
    }

    private fun renderState() {
        // #80: normal CP flow — the user must pick an outcome type first. Until
        // then show only the 4 choices (nothing pre-selected, no form, no CTA).
        if (!outcomeChosen) {
            renderOutcomeChooser()
            return
        }
        btnSubmit?.visibility = View.VISIBLE
        // The outcome type is now chosen in the centre picker, so the 4 top
        // tabs (Booking / Site visit / Postpone / Not Interested) are no longer
        // a selector — hide them. The header title shows the chosen outcome's
        // name instead (set in switchOutcome / the forced-mode setups).
        view?.findViewById<View>(R.id.outcomeTopTabs)?.visibility = View.GONE

        // Top tabs (4)
        styleOutcomeTab(tabBooking, active = activeOutcome == Outcome.BOOKING)
        styleOutcomeTab(tabSiteVisit, active = activeOutcome == Outcome.SITE_VISIT)
        styleOutcomeTab(tabPostpone, active = activeOutcome == Outcome.POSTPONE)
        styleOutcomeTab(tabNotInterested, active = activeOutcome == Outcome.NOT_INTERESTED)

        // Sub-tab row (only on Booking)
        val showSubTabs = activeOutcome == Outcome.BOOKING
        subTabsScroll?.visibility = if (showSubTabs) View.VISIBLE else View.GONE
        if (showSubTabs) {
            styleSubTab(subTabClient, bookingSub == BookingSub.CLIENT)
            styleSubTab(subTabBooking, bookingSub == BookingSub.BOOKING)
            styleSubTab(subTabStaff, bookingSub == BookingSub.STAFF)

            val activePill: TextView? = when (bookingSub) {
                BookingSub.CLIENT -> subTabClient
                BookingSub.BOOKING -> subTabBooking
                BookingSub.STAFF -> subTabStaff
                BookingSub.PROFESSIONAL, BookingSub.OFFICE, BookingSub.CHARGES, BookingSub.PAYMENT -> subTabClient
            }
            val scroll = subTabsScroll
            if (activePill != null && scroll != null) {
                scroll.post {
                    val target = activePill.left - (scroll.width - activePill.width) / 2
                    scroll.smoothScrollTo(target.coerceAtLeast(0), 0)
                }
            }
        }

        // Body swap.
        //  - Booking         : three web-parity tabs group the native sections.
        //  - Site visit      : one-page conversion form.
        //  - Postpone        : 4 free-text fields + follow-up date/time.
        //  - Not Interested  : same 4 free-text fields, no follow-up.
        val bookingActive = activeOutcome == Outcome.BOOKING
        val siteVisitActive = activeOutcome == Outcome.SITE_VISIT
        val postponeActive = activeOutcome == Outcome.POSTPONE
        val notInterestedActive = activeOutcome == Outcome.NOT_INTERESTED

        // Coming Soon is only the fallback now — every outcome has a body.
        bodyComingSoon?.visibility = View.GONE
        val showFindClient = bookingActive && bookingSub == BookingSub.CLIENT &&
            bookingStep == BookingStep.FIND_MOBILE && !isStandaloneBookingMode
        val showClientGroup = bookingActive && bookingSub == BookingSub.CLIENT &&
            (bookingStep == BookingStep.CLIENT_FORM || isStandaloneBookingMode)
        val showBookingFinance = bookingActive && bookingSub == BookingSub.BOOKING
        val showPaymentStaff = bookingActive && bookingSub == BookingSub.STAFF
        bodyFindClient?.visibility = if (showFindClient) View.VISIBLE else View.GONE
        bodyClientForm?.visibility = if (showClientGroup) View.VISIBLE else View.GONE
        bodyProfessional?.visibility = if (showClientGroup) View.VISIBLE else View.GONE
        bodyOffice?.visibility = if (showClientGroup) View.VISIBLE else View.GONE
        bodyBooking?.visibility = if (bookingActive && bookingSub == BookingSub.BOOKING)
            View.VISIBLE else View.GONE
        bodyCharges?.visibility = if (showBookingFinance) View.VISIBLE else View.GONE
        bodyPayment?.visibility = if (showBookingFinance || showPaymentStaff) View.VISIBLE else View.GONE
        groupBookingChargesAdvance?.visibility =
            if (showBookingFinance) View.VISIBLE else View.GONE
        groupBookingPaymentSchedule?.visibility =
            if (showPaymentStaff) View.VISIBLE else View.GONE
        bodyStaff?.visibility = if (showPaymentStaff) View.VISIBLE else View.GONE
        bodySiteVisit?.visibility = if (siteVisitActive) View.VISIBLE else View.GONE
        bodyPostpone?.visibility = if (postponeActive) View.VISIBLE else View.GONE
        bodyNotInterested?.visibility = if (notInterestedActive) View.VISIBLE else View.GONE

        // Edit chip visible from the moment we leave the find-mobile step,
        // so the user can always jump back and re-enter the client mobile.
        val onFindMobile = bookingActive && bookingSub == BookingSub.CLIENT &&
            bookingStep == BookingStep.FIND_MOBILE
        btnBack?.visibility = if (isStandaloneBookingMode && bookingActive) View.VISIBLE else View.GONE
        btnClear?.visibility = if (isStandaloneBookingMode && bookingActive) View.VISIBLE else View.GONE

        // CTA label
        btnSubmit?.text = when {
            siteVisitActive -> "Save"
            postponeActive -> "Save"
            notInterestedActive -> "Save"
            onFindMobile -> "Next"
            bookingActive && bookingSub == BookingSub.STAFF -> "Save Booking"
            bookingActive -> "Next"
            else -> "Close"
        }
        val isFinalStep = siteVisitActive || postponeActive || notInterestedActive ||
            (bookingActive && bookingSub == BookingSub.STAFF)
        if (isFinalStep) {
            when (jointCtaMode) {
                JOINT_CTA_SEND_REVIEW -> btnSubmit?.text = "Send Review"
                JOINT_CTA_COMPLETE -> btnSubmit?.text = "Review & continue"
            }
        }
    }

    private fun styleOutcomeTab(tab: OutcomeTab, active: Boolean) {
        val ctx = context ?: return
        tab.circle?.setBackgroundResource(
            if (active) R.drawable.bg_outcome_tab_active
            else R.drawable.bg_outcome_tab_inactive
        )
        val icon = (tab.circle as? FrameLayout)?.getChildAt(0) as? ImageView
        icon?.imageTintList = android.content.res.ColorStateList.valueOf(
            if (active) Color.WHITE else Color.parseColor("#6A6D78")
        )
        tab.label?.setTextColor(
            if (active) Color.parseColor("#0B61CA") else Color.parseColor("#6A6D78")
        )
        tab.label?.typeface = ResourcesCompat.getFont(
            ctx,
            if (active) R.font.inter_semibold else R.font.inter_medium
        )
        tab.indicator?.visibility = if (active) View.VISIBLE else View.INVISIBLE
    }

    private fun styleSubTab(view: TextView?, active: Boolean) {
        val v = view ?: return
        val ctx = context ?: return
        v.setBackgroundResource(
            if (active) R.drawable.bg_outcome_subtab_active
            else R.drawable.bg_outcome_subtab_inactive
        )
        v.setTextColor(if (active) Color.WHITE else Color.parseColor("#475467"))
        v.typeface = ResourcesCompat.getFont(
            ctx,
            if (active) R.font.inter_semibold else R.font.inter_medium
        )
    }

    // ---- CTA --------------------------------------------------------
    private fun onCtaTap() {
        clearError()
        when (activeOutcome) {
            Outcome.SITE_VISIT -> {
                if (svFixedHint && !lockedFromProposedSv && lockedCpVisit == null) {
                    confirmSvCumCpAfterDetailReload()
                    return
                }
                persistSiteVisit()
                return
            }
            Outcome.POSTPONE -> {
                persistPostpone()
                return
            }
            Outcome.NOT_INTERESTED -> {
                persistNotInterested()
                return
            }
            Outcome.BOOKING -> { /* fall through to the Booking flow below */ }
        }
        // From the mobile-find step, validate, look up an existing lead
        // by phone, and advance to the form (pre-filled when a match is
        // found). Mirrors the BookingCreateFragment flow so a staffer
        // who already engaged this client through the telecaller doesn't
        // have to retype name / address / WhatsApp / email / etc.
        if (bookingSub == BookingSub.CLIENT && bookingStep == BookingStep.FIND_MOBILE) {
            val raw = etClientMobile?.text?.toString().orEmpty().trim()
            if (raw.length < 6) {
                showError("Enter a valid mobile number")
                return
            }
            tvFormPhone?.text = raw
            // Advance immediately for snappy UX — the lookup runs async
            // and prefills fields when (if) a match arrives. Most users
            // type then tap Next and start filling the form; if a lead
            // exists the fields just appear filled by the time they
            // look at them.
            bookingStep = BookingStep.CLIENT_FORM
            renderState()
            lookupAndPrefillClientByPhone(raw)
            return
        }
        // Final submit is on the Staff sub-tab. Anywhere else, Next moves
        // to the next sub-tab in order.
        if (bookingSub == BookingSub.STAFF) {
            val name = etFormName?.text?.toString().orEmpty().trim()
            if (name.isEmpty()) {
                showError("Client name is required (Client Details tab)")
                return
            }
            bookingDateError()?.let {
                showError(it)
                return
            }
            if (staffSaveAs == SaveAs.CONFIRMED) {
                // A failed / in-flight visit-source lookup must not silently
                // become a manual source. Save Draft stays available (web parity).
                visitSourceApprovalBlockMessage()?.let { message ->
                    if (visitSourceLookupFailed()) {
                        bookingSub = BookingSub.BOOKING
                        renderState()
                    }
                    showError(message)
                    return
                }
                val bookingCost = numberOrNull(etChargeBookingCost?.text)
                val advanceAmount = numberOrNull(etPayAdvanceAmount?.text)
                val missing = confirmationMissingFields(bookingCost, advanceAmount)
                if (missing.isNotEmpty()) {
                    showError("Complete required field: ${missing.first()}")
                    return
                }
                confirmationValidationError(bookingCost, advanceAmount)?.let {
                    showError(it)
                    return
                }
            }
            if (requestReferralBeforeNewClientCompletion(::persistBooking)) return
            persistBooking()
            return
        }
        // Required-field gate — block forward navigation until the
        // current tab's must-have field is filled. Keeps the user
        // from landing on Staff with a half-filled booking that the
        // final Save would reject anyway. Tabs with no hard
        // requirement (Charges / Payment money fields are optional
        // — finance team finalises later) fall through cleanly.
        val gateError = currentSubTabRequiredFieldMissing()
        if (gateError != null) {
            showError(gateError)
            return
        }
        bookingSub = nextSubTab(bookingSub)
        // Bump the watermark so the tap-back navigation can let the
        // user jump straight to this sub-tab on a return trip.
        if (bookingSub.ordinal > maxVisitedBookingSub.ordinal) {
            maxVisitedBookingSub = bookingSub
        }
        renderState()
    }

    /**
     * Returns the user-facing error message for whichever required
     * field on the active sub-tab is still blank, or null when the
     * tab is OK to advance from. Matches the asterisk-marked fields
     * in the design — Client Name on CLIENT, Profession on
     * PROFESSIONAL, Office Name on OFFICE, Booking Date + Project on
     * BOOKING. CHARGES / PAYMENT / STAFF have no hard prerequisites
     * here (Staff has its own check on the final Save).
     */
    private fun currentSubTabRequiredFieldMissing(): String? {
        fun isBlankPlaceholder(value: String?, vararg placeholders: String): Boolean {
            val v = value?.trim().orEmpty()
            if (v.isEmpty()) return true
            return placeholders.any { v.equals(it, ignoreCase = true) }
        }
        return when (bookingSub) {
            BookingSub.CLIENT -> {
                if (bookingStep != BookingStep.CLIENT_FORM) null
                else if ((textOrNull(tvFormPhone?.text) ?: textOrNull(etClientMobile?.text)).isNullOrEmpty())
                    "Mobile number is required before continuing"
                else if (etFormName?.text?.toString()?.trim().isNullOrEmpty())
                    "Client Name is required before continuing"
                else null
            }
            BookingSub.PROFESSIONAL, BookingSub.OFFICE -> null
            BookingSub.BOOKING -> {
                when {
                    isBlankPlaceholder(tvBookDate?.text?.toString(), "dd/mm/yyyy") ->
                        "Booking Date is required before continuing"
                    isBlankPlaceholder(tvBookProject?.text?.toString(), "Select Project") ->
                        "Project is required before continuing"
                    else -> null
                }
            }
            BookingSub.CHARGES, BookingSub.PAYMENT, BookingSub.STAFF -> null
        }
    }

    /**
     * Flip the prefilled client form between read-only (default
     * after a successful lookup) and editable. Edit button background
     * + text colour change to signal the state; underlying form
     * fields toggle isEnabled / focusability together.
     */
    private fun toggleEditMode() {
        editEnabled = !editEnabled
        applyEditModeToFields(editEnabled)
        val pill = btnEdit ?: return
        if (editEnabled) {
            pill.setBackgroundResource(R.drawable.bg_outcome_edit_chip_active)
            pill.setTextColor(Color.WHITE)
            pill.text = "Done"
            // Tap-through feedback so the operator knows the lock
            // really did flip — the previous chip-only colour change
            // was easy to miss in bright sunlight.
            Toast.makeText(
                requireContext(),
                "Fields unlocked — edit and tap Done when finished",
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            pill.setBackgroundResource(R.drawable.bg_outcome_edit_chip_inactive)
            pill.setTextColor(Color.parseColor("#2DAE12"))
            pill.text = "Edit"
        }
    }

    // Cached original key listeners so the lock toggle can fully
    // disable typing (setKeyListener(null) is the only universally
    // reliable way to keep the IME from accepting input on Samsung /
    // Xiaomi keyboards — focus + clickable alone leaves a soft IME
    // entry path in some skins) and restore proper input behaviour
    // on unlock. One entry per EditText pointer-identity.
    private val cachedKeyListeners = mutableMapOf<android.widget.EditText, android.text.method.KeyListener?>()

    /**
     * Lock / unlock all PREFILLED form fields in one pass. Covers the
     * Client identity fields AND the Professional/Office groups since
     * any of those can be prefilled from the lead lookup or the
     * clients-master row. Visit-specific fields (Booking / Charges /
     * Payment / Staff) are NOT touched — those are always editable
     * because they're new per booking, not lead-cached.
     */
    private fun applyEditModeToFields(enabled: Boolean) {
        val fields = listOf(
            // Client identity
            etFormName, etFormFather, etFormAltNumber, etFormWhatsApp,
            etFormEmail, etFormHomeDoorNo, etFormHomeStreet,
            etFormHomeAddress, etFormHomeAddressLine2, etFormPincode,
            etFormState, etFormDistrict, etFormLocation,
            // Professional
            etProfDesignation, etProfOtherDepartment, etProfIncome,
            // Office
            etOfficeName, etOfficeEmail, etOfficeMobile, etOfficePhone,
            etOfficeDoorNo, etOfficeStreet, etOfficeAddress,
            etOfficeAddressLine2, etOfficeArea, etOfficePincode,
        )
        fields.forEach { f ->
            f ?: return@forEach
            // CRITICAL: do NOT use isEnabled=false here. Many Material
            // text themes pipe state_enabled=false through to a
            // near-transparent disabled colour on the EditText text,
            // which made the prefilled lead data invisible until the
            // user tapped Edit (which restored isEnabled=true).
            //
            // Lock editability via focus + click suppression + a null
            // keyListener so the IME literally has no input target.
            // Focus alone isn't enough on some OEM keyboards — they
            // re-grant focus on long-press / soft-paste.
            f.isFocusable = enabled
            f.isFocusableInTouchMode = enabled
            f.isClickable = enabled
            f.isLongClickable = enabled
            f.isCursorVisible = enabled
            f.alpha = if (enabled) 1f else 0.95f
            if (!enabled) {
                // Lock: cache the original key listener (only on the
                // FIRST lock so we don't accidentally cache the null
                // we just set) and detach.
                if (!cachedKeyListeners.containsKey(f)) {
                    cachedKeyListeners[f] = f.keyListener
                }
                f.keyListener = null
            } else {
                // Unlock: restore whichever key listener the field had
                // before we touched it. If we never cached one (i.e.
                // the field was created in unlock mode), leave alone.
                cachedKeyListeners[f]?.let { f.keyListener = it }
            }
        }
    }

    /**
     * Push field-staff edits back to the lead. No-op when the form
     * wasn't prefilled (prefilledLeadId is null) or the user never
     * tapped Edit (editEnabled is false). Silent on errors — the
     * booking save already succeeded; lead sync is best-effort.
     */
    private suspend fun pushClientEditsToLeadIfAny() {
        val leadId = prefilledLeadId ?: return
        if (!editEnabled) return
        try {
            val req = UpdateTelecallerLeadRequest(
                leadId = leadId,
                contactName = etFormName?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                emailId = etFormEmail?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                alternateNumber = etFormAltNumber?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                locationPreferred = etFormLocation?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                manualProfile = ManualProfilePatch(
                    clientName = etFormName?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                    pincode = etFormPincode?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                    address = etFormHomeAddress?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                    state = etFormState?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                    district = etFormDistrict?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                    alternateMobileNumber = etFormAltNumber?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                ),
            )
            val resp = api.updateTelecallerLead(session.bearerToken, req)
            android.util.Log.d(
                LOG_TAG,
                "lead update ${if (resp.success) "ok" else "failed: ${resp.error}"}",
            )
        } catch (e: Exception) {
            android.util.Log.w(LOG_TAG, "lead update threw", e)
        }
    }

    /**
     * Lookup an existing client by phone and replay known profile data
     * onto the Client form fields. Telecaller lead data is used first,
     * then the clients master fills anything still blank.
     */
    /**
     * Fires the India Post `/api/pincode` proxy (same one the web hits)
     * and fills Location, District, State from the result — but ONLY
     * when those fields are still blank, so manual entries always win.
     *
     * Locality (stored visually in the Location field on the mobile
     * booking form) maps to the post-office `Name` returned by India
     * Post — see PincodeLookup for the suffix-cleaning and dedup logic.
     * Mirrors mms-external-leads.tsx::usePincodeLocationEnrichment on
     * the web so a pincode typed into the mobile sheet produces the
     * exact same Location/District/State the web would.
     */
    private fun enrichBookingPincode(pin: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val enriched = try {
                com.manjugroups.m_connect.network.PincodeLookup.lookup(pin)
            } catch (_: Throwable) {
                null
            } ?: return@launch
            // Field-blank checks live INSIDE the post-coroutine block so
            // values the operator typed while the network round-trip was
            // in flight aren't trampled. Same anti-overwrite policy as
            // the web's enrichment effect.
            fun isBlank(et: EditText?): Boolean =
                et?.text?.toString()?.trim().isNullOrEmpty()
            if (isBlank(etFormLocation) && !enriched.locality.isNullOrBlank()) {
                etFormLocation?.setText(enriched.locality)
            }
            if (isBlank(etFormDistrict) && !enriched.district.isNullOrBlank()) {
                etFormDistrict?.setText(enriched.district)
            }
            if (isBlank(etFormState) && !enriched.state.isNullOrBlank()) {
                etFormState?.setText(enriched.state)
            }
            // Treat the enrichment as a meaningful form-state change so
            // the auto-save scratchpad picks it up on the next debounce
            // window — without this the user could close the sheet and
            // come back to a pincode without its enriched locality.
            scheduleDraftPushIfActive()
        }
    }

    private fun lookupAndPrefillClientByPhone(phone: String) {
        // Booking source auto-mapping runs once the lead lookup has settled,
        // so the visit-source call carries the linked leadId (web parity).
        val clientLookupJob = viewLifecycleOwner.lifecycleScope.launch {
            // Track a user-friendly reason if the lead lookup misses or
            // fails. We don't early-return on miss because the same
            // phone might still match in the clients master — the
            // function's contract is "lead first, then client". Only
            // surface this toast if BOTH lookups end up empty.
            var leadLookupError: String? = null
            val lead = try {
                val resp = api.searchTelecallerLeadsByPhone(session.bearerToken, phone)
                if (!resp.success) {
                    android.util.Log.d(LOG_TAG, "lead lookup: ${resp.error ?: "no leads"}")
                    // Server-side rejection (FORBIDDEN, scope, etc.) —
                    // record the message but still fall through to the
                    // client master in case that returns something.
                    leadLookupError = resp.error ?: "Lead lookup failed"
                    null
                } else {
                    resp.leads.firstOrNull().also {
                        if (it == null) {
                            android.util.Log.d(LOG_TAG, "lead lookup: no match for $phone")
                            leadLookupError = "No existing lead for $phone"
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w(LOG_TAG, "lead lookup failed", e)
                // Prefer parsed server message; otherwise the exception
                // string. Convex 500s carry the thrown reason in the body.
                val serverMsg = extractHttpErrorMessage(e)
                leadLookupError = serverMsg ?: e.message ?: "Lead lookup network error"
                null
            }
            val client = try {
                val resp = api.searchClientByPhone(session.bearerToken, phone)
                if (!resp.success) {
                    android.util.Log.d(LOG_TAG, "client lookup: ${resp.error ?: "no client"}")
                    null
                } else {
                    resp.client.also {
                        if (it == null) android.util.Log.d(LOG_TAG, "client lookup: no match for $phone")
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w(LOG_TAG, "client lookup failed", e)
                null
            }
            if (lead == null && client == null) {
                // Both lookups missed — only show the captured lead
                // error if we're still on screen. Helps the user
                // distinguish "no record yet" from a real fetch
                // failure (FORBIDDEN, network, etc.). Falls back to a
                // generic message when the lead miss was a clean
                // "no match" and the client miss was also clean.
                if (isAdded) {
                    val msg = leadLookupError ?: "No existing record for $phone — fill the form"
                    toastSafe(msg)
                }
                return@launch
            }
            if (!isAdded) return@launch

            isUpdatingFields = true
            try {
                fun fill(field: EditText?, value: String?) {
                    val v = value?.trim().orEmpty()
                    if (v.isEmpty()) return
                    field?.setText(v)
                }

                lead?.let {
                    val manual = it.manualProfile
                    val ai = it.latestAnalysisProfile
                    val place = it.clientPlaceProfile
                    fill(etFormName, it.contactName ?: manual?.clientName ?: ai?.clientName)
                    fill(etFormEmail, it.emailId)
                    fill(etFormAltNumber, manual?.alternateMobileNumber ?: ai?.alternateMobileNumber)
                    fill(etFormHomeDoorNo, place?.doorNo ?: manual?.doorNo ?: ai?.doorNo)
                    fill(etFormHomeStreet, place?.landmark ?: manual?.address ?: ai?.address)
                    fill(etFormHomeAddress, manual?.address ?: ai?.address ?: it.suggestedVisitAddress)
                    fill(etFormPincode, manual?.pincode ?: ai?.pincode)
                    fill(etFormState, manual?.state ?: ai?.state)
                    fill(etFormDistrict, manual?.district ?: ai?.district)
                    fill(etFormLocation, it.locationPreferred ?: it.clientCity)
                    val mapsUrl = it.suggestedGoogleMapsLink ?: if (it.suggestedVisitLat != null && it.suggestedVisitLng != null) "https://www.google.com/maps?q=${it.suggestedVisitLat},${it.suggestedVisitLng}" else null
                    fill(etFormLocationMap, mapsUrl)
                    if (bookIsAgainstVisit == YesNo.YES) {
                        fill(etBookSvName, it.contactName ?: manual?.clientName ?: ai?.clientName)
                        fill(etBookSvMobile, it.mobileNumber)
                    }
                }
                client?.let { prefillFromClient(it, ::fill) }
                if (lead != null || client != null) {
                    toastSafe("Client details auto-filled from database")
                }
            } finally {
                isUpdatingFields = false
            }

            if (lead != null && !isStandaloneBookingMode) {
                // CP/SV lead-derived data is locked until Edit, so changes
                // can be pushed back to the lead audit trail intentionally.
                prefilledLeadId = lead.id
                editEnabled = false
                applyEditModeToFields(false)
                btnEdit?.visibility = View.VISIBLE
                btnEdit?.setBackgroundResource(R.drawable.bg_outcome_edit_chip_inactive)
                btnEdit?.setTextColor(Color.parseColor("#2DAE12"))
            } else {
                prefilledLeadId = null
                editEnabled = true
                applyEditModeToFields(true)
                btnEdit?.visibility = View.GONE
            }
        }
        bookingClientLookupJob = clientLookupJob
        clientLookupJob.invokeOnCompletion { cause ->
            if (cause == null) refreshVisitSourceLookups()
        }
    }

    // ── Booking source auto-mapping (web booking-new-page parity) ──────────
    // The customer mobile (and, when it differs, the SV mobile) is looked up
    // on /api/bookings/visit-source; the result fills Client Source, source
    // name / mobile, Platform / Secondary, Against SV, SV name / mobile,
    // project / plot and the five Original Staff. Rules: BookingSourceRules.

    private fun bindBookingSourceFields(view: View) {
        groupBookSecondaryCampaign = view.findViewById(R.id.groupBookSecondaryCampaign)
        etBookSecondaryCampaign = view.findViewById(R.id.etBookSecondaryCampaign)
        rowBookVisitSourceStatus = view.findViewById(R.id.rowBookVisitSourceStatus)
        tvBookVisitSourceStatus = view.findViewById(R.id.tvBookVisitSourceStatus)
        view.findViewById<View>(R.id.btnBookVisitSourceRetry)?.setOnClickListener {
            retryVisitSourceLookups()
        }
        (etBookSecondaryCampaign as? android.widget.AutoCompleteTextView)?.setAdapter(
            android.widget.ArrayAdapter(
                view.context,
                android.R.layout.simple_dropdown_item_1line,
                BookingSourceRules.SECONDARY_CAMPAIGN_SUGGESTIONS,
            ),
        )
        etBookSecondaryCampaign?.filters = arrayOf(android.text.InputFilter.AllCaps())

        fun onTextEdited(field: TextView?, action: (String) -> Unit) {
            field?.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = action(s?.toString().orEmpty())
            })
        }
        // Typing by the user marks the field as manual; lookup fills, draft
        // restores and other programmatic fills do not.
        fun isUserEdit() = !applyingVisitSource && !draftSuppressSave && !isUpdatingFields
        onTextEdited(etBookSourceName) {
            if (isUserEdit()) bookingSourcePrefill.markEdited(SOURCE_KEY_CLIENT_SOURCE_NAME, it)
        }
        onTextEdited(etBookSourceMobile) {
            if (isUserEdit()) bookingSourcePrefill.markEdited(SOURCE_KEY_CLIENT_SOURCE_MOBILE, it)
            // For a "Site Visit" source this mobile stands in for the SV mobile.
            if (!applyingVisitSource) refreshVisitSourceLookups()
        }
        onTextEdited(etBookSecondaryCampaign) {
            if (isUserEdit()) bookingSourcePrefill.markEdited(SOURCE_KEY_SECONDARY_CAMPAIGN, it)
        }
        onTextEdited(tvBookSource) {
            updateSecondaryCampaignVisibility()
            if (!applyingVisitSource) refreshVisitSourceLookups()
        }
        onTextEdited(etBookSvMobile) {
            if (!applyingVisitSource) refreshVisitSourceLookups()
        }
    }

    /** CP id the sheet was opened from (CP outcome flow only). */
    private fun visitSourceCpVisitId(): String? =
        if (isSiteVisitMode || isStandaloneBookingMode) null
        else arguments?.getString(ARG_CP_VISIT_ID)?.takeIf { it.isNotBlank() }

    private fun currentCustomerMobileDigits(): String =
        BookingSourceRules.lastTenDigits(textOrNull(etClientMobile?.text) ?: textOrNull(tvFormPhone?.text))

    private fun currentSvMobileDigits(): String =
        BookingSourceRules.svMobileDigits(
            svMobile = etBookSvMobile?.text?.toString(),
            clientSource = tvBookSource?.text?.toString(),
            clientSourceMobile = etBookSourceMobile?.text?.toString(),
        )

    private fun currentIsDifferentSvMobile(): Boolean =
        BookingSourceRules.isDifferentSvMobile(
            isAgainstSv = bookIsAgainstVisit == YesNo.YES,
            svDigits = currentSvMobileDigits(),
            customerDigits = currentCustomerMobileDigits(),
        )

    /** Web mappedInternalExchange: an Internal Exchange that maps its source booking. */
    private fun isMappedInternalExchange(): Boolean =
        textOrNull(tvBookType?.text) == "INTERNAL EXCHANGE" && !bookExchangeManualEntry

    private fun isCampaignClientSource(): Boolean =
        BookingSourceRules.isCampaignSource(textOrNull(tvBookSource?.text), bookingCampaignOptions)

    private fun isClientSourceLocked(): Boolean =
        BookingSourceRules.isClientSourceLocked(
            openedFromVisit = argSiteVisitId != null || visitSourceCpVisitId() != null,
            // The sheet has no "lead passed in" entry point (web ?leadId=).
            linkedLeadPassedIn = false,
            lookupClientSource = activeVisitSource?.clientSource,
            isSuperAdmin = BookingSourceRules.isSuperAdmin(session.role),
        )

    private fun visitSourceLookupFailed(): Boolean =
        customerVisitLookup.failed || svVisitLookup.failed

    /** Rule 7: why Send for approval is blocked right now, or null. */
    private fun visitSourceApprovalBlockMessage(): String? =
        BookingSourceRules.approvalBlockMessage(
            sendingForApproval = true,
            mappedInternalExchange = isMappedInternalExchange(),
            lookupFailed = visitSourceLookupFailed(),
            lookupRunning = customerVisitLookup.loading || svVisitLookup.loading,
        )

    /** Re-evaluates which lookups should run (rules 2 and 4). Requests are
     *  keyed, so this only hits the network when the inputs changed. */
    private fun refreshVisitSourceLookups() {
        if (view == null || !isAdded) return
        val customer = currentCustomerMobileDigits()
        val svDigits = currentSvMobileDigits()
        val different = currentIsDifferentSvMobile()
        val siteVisitId = argSiteVisitId
        val cpVisitId = visitSourceCpVisitId()
        // Which result is active changes with the SV mobile, or when a lookup is dropped.
        var activeChanged = different != lastDifferentSvMobile
        lastDifferentSvMobile = different
        activeChanged = startVisitSourceLookup(
            customerVisitLookup,
            phone = customer.takeIf { it.length == 10 },
            leadId = prefilledLeadId,
            siteVisitId = if (different) null else siteVisitId,
            cpVisitId = if (different) null else cpVisitId,
        ) || activeChanged
        activeChanged = startVisitSourceLookup(
            svVisitLookup,
            phone = svDigits.takeIf { different },
            leadId = null,
            siteVisitId = siteVisitId,
            cpVisitId = cpVisitId,
        ) || activeChanged
        renderVisitSourceStatus()
        if (activeChanged) applyVisitSource()
    }

    /** Starts (or drops) one lookup. Returns true when a held result was dropped. */
    private fun startVisitSourceLookup(
        lookup: VisitSourceLookup,
        phone: String?,
        leadId: String?,
        siteVisitId: String?,
        cpVisitId: String?,
    ): Boolean {
        if (phone == null) {
            if (lookup.key == null && !lookup.loading && !lookup.failed) return false
            val hadSource = lookup.source != null
            lookup.job?.cancel()
            lookup.key = null
            lookup.loading = false
            lookup.failed = false
            lookup.source = null
            return hadSource
        }
        val key = listOf(phone, leadId, siteVisitId, cpVisitId).joinToString("|") { it.orEmpty() }
        if (key == lookup.key) return false
        val hadSource = lookup.source != null
        lookup.job?.cancel()
        lookup.key = key
        lookup.loading = true
        lookup.failed = false
        lookup.source = null
        lookup.job = viewLifecycleOwner.lifecycleScope.launch {
            var failed = false
            val source = try {
                val resp = api.getBookingVisitSource(
                    token = session.bearerToken,
                    phone = phone,
                    leadId = leadId,
                    siteVisitId = siteVisitId,
                    cpVisitId = cpVisitId,
                )
                resp.source.takeIf { resp.success }
            } catch (e: CancellationException) {
                throw e
            } catch (e: retrofit2.HttpException) {
                // 5xx = the lookup failed; 400/401/403 = phone / auth problem.
                failed = e.code() >= 500
                null
            } catch (e: Exception) {
                Log.w(LOG_TAG, "visit-source lookup failed", e)
                failed = true
                null
            }
            if (!isAdded || lookup.key != key) return@launch
            lookup.loading = false
            // Ignore a response for a mobile that has changed since the request.
            val currentPhone = if (lookup === customerVisitLookup) currentCustomerMobileDigits()
                else currentSvMobileDigits()
            if (currentPhone != phone) {
                lookup.key = null
                renderVisitSourceStatus()
                refreshVisitSourceLookups()
                return@launch
            }
            lookup.failed = failed
            lookup.source = source
            renderVisitSourceStatus()
            applyVisitSource()
        }
        return hadSource
    }

    private fun retryVisitSourceLookups() {
        listOf(customerVisitLookup, svVisitLookup).forEach { if (it.failed) it.key = null }
        refreshVisitSourceLookups()
    }

    /** Rule 3: writes the active lookup result into the form. */
    private fun applyVisitSource() {
        if (view == null || !isAdded) return
        val different = currentIsDifferentSvMobile()
        val source = (if (different) svVisitLookup else customerVisitLookup).source
        activeVisitSource = source
        renderClientSourceLock()
        if (source == null || isMappedInternalExchange()) return
        applyingVisitSource = true
        try {
            val fields = BookingSourceRules.sourceFields(source)
            fun fill(key: String, field: TextView?, incoming: String) {
                val current = field?.text?.toString().orEmpty()
                val next = bookingSourcePrefill.value(key, current, incoming, replaceInitial = true)
                if (next != current) field?.text = next
            }
            fill(SOURCE_KEY_CLIENT_SOURCE, tvBookSource, fields.clientSource)
            fill(SOURCE_KEY_CLIENT_SOURCE_NAME, etBookSourceName, fields.clientSourceName)
            fill(
                SOURCE_KEY_CLIENT_SOURCE_MOBILE,
                etBookSourceMobile,
                BookingSourceRules.fitMobile(fields.clientSourceMobile),
            )
            fill(SOURCE_KEY_SECONDARY_CAMPAIGN, etBookSecondaryCampaign, fields.secondaryCampaign.uppercase(Locale.US))
            bookIsAgainstVisit =
                if (BookingSourceRules.isAgainstSiteVisit(source)) YesNo.YES else YesNo.NO
            refreshBookingRadios()
            source.svName?.takeIf { it.isNotEmpty() }?.let { svName ->
                if (etBookSvName?.text?.toString()?.trim().isNullOrEmpty() || different) {
                    etBookSvName?.setText(svName)
                }
            }
            source.svMobileNo?.takeIf { it.isNotEmpty() }?.let { svMobile ->
                if (etBookSvMobile?.text?.toString()?.trim().isNullOrEmpty()) {
                    etBookSvMobile?.setText(BookingSourceRules.fitMobile(svMobile))
                }
            }
            applyVisitSourceProjectAndPlot(source, overwrite = different)
            source.originalStaff?.let(::applyOriginalStaffDefaults)
        } finally {
            applyingVisitSource = false
        }
        updateSecondaryCampaignVisibility()
        renderClientSourceLock()
        scheduleDraftPushIfActive()
        // Against SV / SV mobile may have changed: the SV-mobile lookup may now apply.
        refreshVisitSourceLookups()
    }

    /** Project / plot from the visit when not chosen yet (overwritten for the
     *  SV-mobile lookup), through the normal selection code so plot-prefill
     *  pricing runs as usual. */
    private fun applyVisitSourceProjectAndPlot(source: BookingVisitSource, overwrite: Boolean) {
        val projectId = source.projectId?.takeIf { it.isNotBlank() }
        val plotId = source.plotId?.takeIf { it.isNotBlank() }
        val wantsProject = projectId != null && (bookingProject == null || overwrite) &&
            bookingProject?.id != projectId
        val wantsPlot = plotId != null && (bookingUnit == null || overwrite) && bookingUnit?.id != plotId
        if (!wantsProject && !wantsPlot) return
        viewLifecycleOwner.lifecycleScope.launch {
            if (wantsProject && projectId != null) {
                val project = bookingProjectCache.firstOrNull { it.id == projectId }
                    ?: runCatching { api.getMarketingProjects(session.bearerToken) }.getOrNull()
                        ?.takeIf { it.success }?.projects?.firstOrNull { it.id == projectId }
                    ?: MarketingProject(id = projectId, name = source.projectName)
                if (!isAdded) return@launch
                if ((bookingProject == null || overwrite) && bookingProject?.id != projectId) {
                    selectBookingProject(project)
                }
            }
            val unitProjectId = bookingProject?.id ?: return@launch
            // Never pair a plot with a different project.
            if (plotId == null || (projectId != null && projectId != unitProjectId)) return@launch
            if ((bookingUnit == null || overwrite) && bookingUnit?.id != plotId) {
                bookingUnit = InventoryUnit(
                    id = plotId,
                    projectId = unitProjectId,
                    unitNumber = source.plotNo,
                    status = "available",
                )
                tvBookPlot?.text = source.plotNo ?: "Selected plot"
                loadBookingPlotPrefill(force = true)
                scheduleDraftPushIfActive()
            }
        }
    }

    /** Seeds the Original Staff from the visit, then fills empty slots up the
     *  reporting chain. A slot the user picked by hand is never replaced. */
    private fun applyOriginalStaffDefaults(seeds: com.manjugroups.m_connect.network.BookingOriginalStaffSeeds) {
        // The GM template rule loads at the same time as the staff list.
        val scope = viewLifecycleOwner.lifecycleScope
        val gmRule = bookingGmRuleLoader.load(scope)
        withBookingStaffCache { staff -> scope.launch {
            val rule = gmRule.await()
            if (!isAdded) return@launch
            val defaults = BookingSourceRules.resolveOriginalStaffDefaults(staff, seeds, rule)
            val staffById = staff.filter { it.id != null }.associateBy { it.id!! }
            for ((role, incoming) in defaults) {
                val current = originalStaff(role)?.id.orEmpty()
                val next = bookingSourcePrefill.value(
                    role.key,
                    current,
                    incoming,
                    priority = BookingSourceRules.AutoPrefill.PRIORITY_VISIT,
                )
                if (next == current) continue
                val picked = staffById[next] ?: StaffData(
                    id = next,
                    name = null,
                    phone = null,
                    role = null,
                    designation = null,
                    status = null,
                    employeeId = null,
                    department = null,
                )
                setOriginalStaff(role, picked, manual = false)
            }
        } }
    }

    private fun withBookingStaffCache(block: (List<StaffData>) -> Unit) {
        if (bookingStaffCache.isNotEmpty()) {
            block(bookingStaffCache)
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val staff = try {
                api.getStaff(session.bearerToken, status = "active").staff
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(LOG_TAG, "staff load for original staff failed", e)
                return@launch
            }
            if (!isAdded) return@launch
            if (bookingStaffCache.isEmpty()) bookingStaffCache = staff
            block(bookingStaffCache)
        }
    }

    private fun originalStaff(role: BookingSourceRules.OriginalStaffRole): StaffData? = when (role) {
        BookingSourceRules.OriginalStaffRole.AVP -> bookingStaffAvp
        BookingSourceRules.OriginalStaffRole.GM -> bookingStaffGm
        BookingSourceRules.OriginalStaffRole.SENIOR_MANAGER -> bookingStaffSm
        BookingSourceRules.OriginalStaffRole.BDO -> bookingStaffBdo
        BookingSourceRules.OriginalStaffRole.TELECALLER -> bookingStaffTelecaller
    }

    private fun setOriginalStaff(
        role: BookingSourceRules.OriginalStaffRole,
        staff: StaffData,
        manual: Boolean,
    ) {
        if (manual) bookingSourcePrefill.markEdited(role.key, staff.id.orEmpty())
        val label = staff.name ?: "Selected"
        when (role) {
            BookingSourceRules.OriginalStaffRole.AVP -> { bookingStaffAvp = staff; tvStaffAvp?.text = label }
            BookingSourceRules.OriginalStaffRole.GM -> { bookingStaffGm = staff; tvStaffGm?.text = label }
            BookingSourceRules.OriginalStaffRole.SENIOR_MANAGER -> { bookingStaffSm = staff; tvStaffSm?.text = label }
            BookingSourceRules.OriginalStaffRole.BDO -> { bookingStaffBdo = staff; tvStaffBdo?.text = label }
            BookingSourceRules.OriginalStaffRole.TELECALLER -> {
                bookingStaffTelecaller = staff
                tvStaffTelecaller?.text = label
            }
        }
    }

    /** Rule 1: the Client Source list for the chosen project. */
    private fun loadClientSourceOptions(onLoaded: (() -> Unit)? = null) {
        if (view == null || !isAdded) return
        val projectId = bookingProject?.id?.takeIf { it.isNotBlank() }
        val key = projectId.orEmpty()
        if (key == bookingClientSourceOptionsKey) {
            onLoaded?.invoke()
            return
        }
        bookingClientSourceOptionsKey = key
        viewLifecycleOwner.lifecycleScope.launch {
            val resp = try {
                api.getBookingClientSourceOptions(session.bearerToken, projectId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(LOG_TAG, "client-source-options failed", e)
                null
            }
            if (!isAdded || bookingClientSourceOptionsKey != key) return@launch
            if (resp?.success == true && !resp.options.isNullOrEmpty()) {
                bookingClientSourceOptions = resp.options
                bookingCampaignOptions = resp.campaignOptions.orEmpty()
            } else {
                // Keep the static list (+ "Client Place (CP)"); retry next time.
                bookingClientSourceOptions = null
                bookingCampaignOptions = emptyList()
                bookingClientSourceOptionsKey = null
            }
            updateSecondaryCampaignVisibility()
            onLoaded?.invoke()
        }
    }

    private fun updateSecondaryCampaignVisibility() {
        groupBookSecondaryCampaign?.visibility =
            if (isCampaignClientSource()) View.VISIBLE else View.GONE
    }

    /** Rule 5: the four Client Source fields are read-only for a visit source. */
    private fun renderClientSourceLock() {
        val locked = isClientSourceLocked()
        view?.findViewById<View>(R.id.rowBookSource)?.alpha = if (locked) 0.6f else 1f
        listOf(etBookSourceName, etBookSourceMobile, etBookSecondaryCampaign).forEach { f ->
            f ?: return@forEach
            // Same lock technique as applyEditModeToFields: keep the text
            // readable, take away focus and the key listener.
            f.isFocusable = !locked
            f.isFocusableInTouchMode = !locked
            f.isClickable = !locked
            f.isLongClickable = !locked
            f.isCursorVisible = !locked
            f.alpha = if (locked) 0.6f else 1f
            if (locked) {
                if (!cachedKeyListeners.containsKey(f)) cachedKeyListeners[f] = f.keyListener
                f.keyListener = null
            } else {
                cachedKeyListeners[f]?.let { f.keyListener = it }
            }
        }
    }

    /** Rule 7: "looking up" / "failed + Retry" under Client Source. */
    private fun renderVisitSourceStatus() {
        val failed = visitSourceLookupFailed()
        val loading = customerVisitLookup.loading || svVisitLookup.loading
        rowBookVisitSourceStatus?.visibility = if (failed || loading) View.VISIBLE else View.GONE
        tvBookVisitSourceStatus?.text =
            if (failed) "Visit/source lookup failed." else "Looking up visit/source…"
        tvBookVisitSourceStatus?.setTextColor(Color.parseColor(if (failed) "#B42318" else "#667085"))
        view?.findViewById<View>(R.id.btnBookVisitSourceRetry)?.visibility =
            if (failed) View.VISIBLE else View.GONE
    }

    /** Draft restore: keep the fields the user had edited by hand protected. */
    private fun restoreBookingSourceManualKeys(map: Map<String, String?>) {
        val keys = map["bookSourceManualKeys"]?.split(",")?.map { it.trim() }
            ?.filter { it.isNotEmpty() }.orEmpty()
        for (key in keys) {
            val value = when (key) {
                SOURCE_KEY_CLIENT_SOURCE -> map["tvBookSource"]
                SOURCE_KEY_CLIENT_SOURCE_NAME -> map["etBookSourceName"]
                SOURCE_KEY_CLIENT_SOURCE_MOBILE -> map["etBookSourceMobile"]
                SOURCE_KEY_SECONDARY_CAMPAIGN -> map["etBookSecondaryCampaign"]
                BookingSourceRules.OriginalStaffRole.AVP.key -> map["bookingStaffAvpId"]
                BookingSourceRules.OriginalStaffRole.GM.key -> map["bookingStaffGmId"]
                BookingSourceRules.OriginalStaffRole.SENIOR_MANAGER.key -> map["bookingStaffSmId"]
                BookingSourceRules.OriginalStaffRole.BDO.key -> map["bookingStaffBdoId"]
                BookingSourceRules.OriginalStaffRole.TELECALLER.key -> map["bookingStaffTelecallerId"]
                else -> continue
            }
            bookingSourcePrefill.markEdited(key, value.orEmpty())
        }
    }

    /** Standalone "Clear": forget the previous customer's source mapping. */
    private fun resetBookingSourceAutoMapping() {
        listOf(customerVisitLookup, svVisitLookup).forEach {
            it.job?.cancel()
            it.key = null
            it.loading = false
            it.failed = false
            it.source = null
        }
        bookingSourcePrefill.clear()
        activeVisitSource = null
        lastDifferentSvMobile = false
        updateSecondaryCampaignVisibility()
        renderClientSourceLock()
        renderVisitSourceStatus()
    }

    private fun parseAddressString(addressStr: String?): Map<String, String> {
        val str = addressStr?.trim().orEmpty()
        if (str.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, String>()
        val parts = str.split(",")
        for (part in parts) {
            val pieces = part.split(":", limit = 2)
            if (pieces.size == 2) {
                val key = pieces[0].trim().lowercase(Locale.US)
                val value = pieces[1].trim()
                if (value.isNotEmpty()) {
                    result[key] = value
                }
            }
        }
        return result
    }

    private fun prefillFromClient(
        client: ClientProfile,
        fill: (EditText?, String?) -> Unit,
    ) {
        fun fillLabel(field: TextView?, value: String?) {
            val v = value?.trim().orEmpty()
            if (v.isEmpty()) return
            field?.text = v
        }
        fillLabel(tvFormTitle, client.title)
        fill(etFormName, client.clientName)
        fill(etFormFather, client.fatherSpouseName)
        fillLabel(tvFormDob, client.dateOfBirth)
        fillLabel(tvFormAnniversary, client.anniversaryDate)
        fillLabel(tvFormNationality, client.nationality)
        fill(etFormAltNumber, client.alternateNumbers)
        fill(etFormWhatsApp, client.whatsappNumber)
        fill(etFormEmail, client.email)

        val homeParsed = parseAddressString(client.homeAddress ?: client.formattedAddress ?: client.addressLine1)
        fill(etFormHomeDoorNo, client.doorNo ?: homeParsed["door no"] ?: homeParsed["doorno"])
        fill(etFormHomeStreet, client.streetName ?: client.addressLine1 ?: homeParsed["street"] ?: homeParsed["street name"])
        fill(etFormHomeAddress, client.homeAddress ?: client.formattedAddress ?: client.addressLine1 ?: homeParsed["address"])
        fill(etFormHomeAddressLine2, client.addressLine2 ?: client.landmark ?: homeParsed["address line 2"] ?: homeParsed["landmark"])
        fill(etFormPincode, client.pincode ?: homeParsed["pincode"])
        fill(etFormState, client.state ?: homeParsed["state"])
        fill(etFormDistrict, client.district ?: homeParsed["district"])
        fill(etFormLocation, client.location ?: homeParsed["location"])
        val mapLink = client.googleMapsLink ?: if (client.lat != null && client.lng != null) "https://www.google.com/maps?q=${client.lat},${client.lng}" else null
        fill(etFormLocationMap, mapLink)

        fillLabel(tvProfProfession, client.profession)
        val isSalaried = client.profession.equals("Salaried", ignoreCase = true)
        groupProfDepartment?.visibility = if (isSalaried) View.VISIBLE else View.GONE
        if (isSalaried) {
            val department = client.department?.trim().orEmpty()
            val standardDepartments = setOf("Admin", "Sales", "HR", "Software Developer")
            if (department.isNotBlank()) {
                if (department in standardDepartments) {
                    tvProfDepartment?.text = department
                    groupProfOtherDepartment?.visibility = View.GONE
                } else {
                    tvProfDepartment?.text = "Other"
                    fill(etProfOtherDepartment, department)
                    groupProfOtherDepartment?.visibility = View.VISIBLE
                }
            }
        }
        fill(etProfDesignation, client.designation)
        fill(etProfIncome, client.incomePerAnnum)

        val officeParsed = parseAddressString(client.officeAddress ?: client.officeAddressLine1)
        fill(etOfficeName, client.officeName)
        fill(etOfficeEmail, client.officeEmail)
        fill(etOfficeMobile, client.officeMobile)
        fill(etOfficePhone, client.officePhone)
        fill(etOfficeDoorNo, client.officeDoorNo ?: officeParsed["door no"] ?: officeParsed["doorno"])
        fill(etOfficeStreet, client.officeStreet ?: officeParsed["street"] ?: officeParsed["street name"])
        fill(etOfficeAddress, client.officeAddressLine1 ?: client.officeAddress ?: officeParsed["address line 1"] ?: officeParsed["address"])
        fill(etOfficeAddressLine2, client.officeAddressLine2 ?: officeParsed["address line 2"] ?: officeParsed["landmark"])
        fill(etOfficeArea, client.officeArea ?: officeParsed["area"])
        fill(etOfficePincode, client.officePincode ?: officeParsed["pincode"])

        fill(etStaffAadhar, client.aadhaar)
        fill(etStaffPancard, client.pan)
        fill(etStaffRefName1, client.referenceName1)
        fill(etStaffRefMobile1, client.referenceMobile1)
        fill(etStaffRefProf1, client.referenceProfession1)
        fill(etStaffRefName2, client.referenceName2)
        fill(etStaffRefMobile2, client.referenceMobile2)
        fill(etStaffRefProf2, client.referenceProfession2)

        if (bookIsAgainstVisit == YesNo.YES) {
            fill(etBookSvName, client.clientName)
            fill(etBookSvMobile, client.mobileNumber)
        }

        if (!client.clientImageStorageId.isNullOrBlank()) {
            clientImageStorageId = client.clientImageStorageId
            clientImageFileName = client.clientImageFileName ?: "client-photo.jpg"
            renderClientImage()
        }
    }

    /**
     * Walks the inflated view tree and re-styles the trailing " *" on
     * any TextView whose text ends with it, painting just the star in
     * the destructive red used by the rest of the app. Idempotent —
     * safe to call multiple times because the SpannableString
     * replacement preserves the underlying characters byte-for-byte;
     * a re-run just re-applies the same span on the same characters.
     *
     * We intentionally only colour the LAST trailing asterisk after
     * trimming, not arbitrary "*" inside the label, so a label like
     * "Promo Offers T&C" stays untouched and a label like "Booking
     * Date *" gets only its tail star reddened.
     *
     * Color choice (#D92D20) mirrors the web's `var(--bad)` / Tailwind
     * destructive token so the visual cue is consistent across
     * surfaces — the web booking form renders its required-field
     * asterisks in the same red.
     */
    private fun colorizeRequiredStarsRedRecursively(root: android.view.ViewGroup) {
        val redColor = Color.parseColor("#D92D20")
        fun visit(group: android.view.ViewGroup) {
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i)
                if (child is android.view.ViewGroup) {
                    visit(child)
                } else if (child is android.widget.TextView) {
                    val raw = child.text?.toString() ?: continue
                    if (!raw.trimEnd().endsWith("*")) continue
                    val starIdx = raw.lastIndexOf('*')
                    if (starIdx < 0) continue
                    val styled = android.text.SpannableString(raw)
                    styled.setSpan(
                        android.text.style.ForegroundColorSpan(redColor),
                        starIdx,
                        starIdx + 1,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    child.text = styled
                }
            }
        }
        visit(root)
    }

    // ──────────────────────────────────────────────────────────────
    // Booking-form draft auto-save helpers. Three pieces:
    //   1. collectFormState() — snapshot every captured field into a
    //      map<String, String?> that round-trips through Gson.
    //   2. applyFormState(map) — restore those values into the
    //      EditTexts / TextViews on dialog re-open. Wrapped in
    //      `draftSuppressSave` so the TextWatcher pulse this kicks
    //      off doesn't immediately push the same blob back to the
    //      server (would be a no-op but burns network).
    //   3. attachDraftWatchers() — attach a single TextWatcher to
    //      every form EditText that schedules a debounced push().
    //
    // The picker rows (Title, Project, Plot, Booking Type, etc.)
    // update their TextView text directly in the existing onClick
    // handlers — those call scheduleDraftPushIfActive() as well so
    // dropdowns are captured too.
    // ──────────────────────────────────────────────────────────────

    private fun collectFormState(): Map<String, String?> {
        fun et(field: android.widget.EditText?) = field?.text?.toString()
        fun tv(field: android.widget.TextView?) = field?.text?.toString()
        return mapOf(
            // Client tab
            "etClientMobile" to et(etClientMobile),
            "tvFormClientPhone" to tv(tvFormPhone),
            "tvFormClientTitle" to tv(tvFormTitle),
            "etFormName" to et(etFormName),
            "etFormFather" to et(etFormFather),
            "tvFormDob" to tv(tvFormDob),
            "tvFormAnniversary" to tv(tvFormAnniversary),
            "tvFormNationality" to tv(tvFormNationality),
            "etFormAltNumber" to et(etFormAltNumber),
            "etFormWhatsApp" to et(etFormWhatsApp),
            "etFormEmail" to et(etFormEmail),
            "etFormHomeDoorNo" to et(etFormHomeDoorNo),
            "etFormHomeStreet" to et(etFormHomeStreet),
            "etFormHomeAddress" to et(etFormHomeAddress),
            "etFormHomeAddressLine2" to et(etFormHomeAddressLine2),
            "etFormPincode" to et(etFormPincode),
            "etFormState" to et(etFormState),
            "etFormDistrict" to et(etFormDistrict),
            "etFormLocation" to et(etFormLocation),
            // Professional
            "tvProfProfession" to tv(tvProfProfession),
            "tvProfDepartment" to tv(tvProfDepartment),
            "etProfOtherDepartment" to et(etProfOtherDepartment),
            "etProfDesignation" to et(etProfDesignation),
            "etProfIncome" to et(etProfIncome),
            // Office
            "etOfficeName" to et(etOfficeName),
            "etOfficeEmail" to et(etOfficeEmail),
            "etOfficeMobile" to et(etOfficeMobile),
            "etOfficePhone" to et(etOfficePhone),
            "etOfficeDoorNo" to et(etOfficeDoorNo),
            "etOfficeStreet" to et(etOfficeStreet),
            "etOfficeAddress" to et(etOfficeAddress),
            "etOfficeAddressLine2" to et(etOfficeAddressLine2),
            "etOfficeArea" to et(etOfficeArea),
            "etOfficePincode" to et(etOfficePincode),
            // Booking
            "tvBookType" to tv(tvBookType),
            "bookConversionManualEntry" to bookConversionManualEntry.toString(),
            "etBookConversionProject" to et(etBookConversionProject),
            "etBookConversionPlot" to et(etBookConversionPlot),
            "etBookConversionCredit" to et(etBookConversionCredit),
            "etBookConversionNotes" to et(etBookConversionNotes),
            "etBookConversionSourceBooking" to et(etBookConversionSourceBooking),
            "bookExchangeManualEntry" to bookExchangeManualEntry.toString(),
            "etBookExchangeProject" to et(etBookExchangeProject),
            "etBookExchangePlot" to et(etBookExchangePlot),
            "etBookExchangeExtent" to et(etBookExchangeExtent),
            "etBookExchangeLookupProject" to et(etBookExchangeLookupProject),
            "etBookExchangeLookupPlot" to et(etBookExchangeLookupPlot),
            "etBookExchangeMobile" to et(etBookExchangeMobile),
            "etBookExchangeSourceBooking" to et(etBookExchangeSourceBooking),
            "etBookExchangeValue" to et(etBookExchangeValue),
            "etBookExchangeNotes" to et(etBookExchangeNotes),
            "tvBookSource" to tv(tvBookSource),
            "etBookSourceName" to et(etBookSourceName),
            "etBookSourceMobile" to et(etBookSourceMobile),
            "etBookSecondaryCampaign" to et(etBookSecondaryCampaign),
            "bookSourceManualKeys" to bookingSourcePrefill.manualKeys().joinToString(","),
            "etBookReferralBenefit" to et(etBookReferralBenefit),
            "etBookCef" to et(etBookCef),
            "tvBookDate" to tv(tvBookDate),
            "tvBookProject" to tv(tvBookProject),
            "tvBookPlot" to tv(tvBookPlot),
            "tvBookProperty" to tv(tvBookProperty),
            "tvBookMode" to tv(tvBookMode),
            "etBookSvName" to et(etBookSvName),
            "etBookSvMobile" to et(etBookSvMobile),
            // Charges
            "etChargeBookingCost" to et(etChargeBookingCost),
            "etChargeGuidelineValue" to et(etChargeGuidelineValue),
            "etChargeSpecialConsideration" to et(etChargeSpecialConsideration),
            "etChargeDiscountApprovedBy" to et(etChargeDiscountApprovedBy),
            "etChargeScReason" to et(etChargeScReason),
            "etChargeScValidity" to et(etChargeScValidity),
            "etChargePromoOffers" to et(etChargePromoOffers),
            "tvChargePromoTnc" to tv(tvChargePromoTnc),
            "etChargePromoValue" to et(etChargePromoValue),
            "etChargeOfferValidity" to et(etChargeOfferValidity),
            // Payment
            "tvPayPaymentMode" to tv(tvPayPaymentMode),
            "tvPayLoanBank" to tv(tvPayLoanBank),
            "tvPayLoanBranch" to tv(tvPayLoanBranch),
            "tvPayPlan" to tv(tvPayPlan),
            "etPayRegCharges" to et(etPayRegCharges),
            "etPayGstAmount" to et(etPayGstAmount),
            "etPayDocCharges" to et(etPayDocCharges),
            "etPayPattaCharges" to et(etPayPattaCharges),
            "etPayOtherCharges" to et(etPayOtherCharges),
            "etPayAdvanceAmount" to et(etPayAdvanceAmount),
            "etPayTransactionId" to et(etPayTransactionId),
            "advanceProofStorageId" to advanceProofStorageId,
            "advanceProofFileName" to advanceProofFileName,
            "etPayInstrumentNo" to et(etPayInstrumentNo),
            "etPayBankName" to et(etPayBankName),
            "etPayBankBranch" to et(etPayBankBranch),
            "tvPayInstrumentDate" to tv(tvPayInstrumentDate),
            "tvPayAllotDate" to tv(tvPayAllotDate),
            "etPayAllotDue" to et(etPayAllotDue),
            "tvPay2Date" to tv(tvPay2Date),
            "etPay2Mode" to et(etPay2Mode),
            "tvPay3Date" to tv(tvPay3Date),
            "etPay3Mode" to et(etPay3Mode),
            "tvPay4Date" to tv(tvPay4Date),
            "etPay4Mode" to et(etPay4Mode),
            "tvPayPrefReg" to tv(tvPayPrefReg),
            // Staff
            "tvStaffAvp" to tv(tvStaffAvp),
            "tvStaffGm" to tv(tvStaffGm),
            "tvStaffSm" to tv(tvStaffSm),
            "tvStaffBdo" to tv(tvStaffBdo),
            "tvStaffTelecaller" to tv(tvStaffTelecaller),
            "etStaffAadhar" to et(etStaffAadhar),
            "aadhaarDocumentStorageId" to aadhaarDocumentStorageId,
            "aadhaarDocumentFileName" to aadhaarDocumentFileName,
            "aadhaarBackDocumentStorageId" to aadhaarBackDocumentStorageId,
            "aadhaarBackDocumentFileName" to aadhaarBackDocumentFileName,
            "etStaffPancard" to et(etStaffPancard),
            "panDocumentStorageId" to panDocumentStorageId,
            "panDocumentFileName" to panDocumentFileName,
            "cefFormFrontDocumentStorageId" to cefFormFrontDocumentStorageId,
            "cefFormFrontDocumentFileName" to cefFormFrontDocumentFileName,
            "cefFormBackDocumentStorageId" to cefFormBackDocumentStorageId,
            "cefFormBackDocumentFileName" to cefFormBackDocumentFileName,
            "tvStaffDocPrep" to tv(tvStaffDocPrep),
            // References
            "etStaffRefName1" to et(etStaffRefName1),
            "etStaffRefMobile1" to et(etStaffRefMobile1),
            "etStaffRefProf1" to et(etStaffRefProf1),
            "etStaffRefName2" to et(etStaffRefName2),
            "etStaffRefMobile2" to et(etStaffRefMobile2),
            "etStaffRefProf2" to et(etStaffRefProf2),
            // Object-backed selections — the labels above can't rebuild
            // these on restore, and they feed the submit payload
            // (projectId/plotId) plus the Special-plan gate.
            "bookingProjectId" to bookingProject?.id,
            "bookingUnitId" to bookingUnit?.id,
            "bookingStaffAvpId" to bookingStaffAvp?.id,
            "bookingStaffGmId" to bookingStaffGm?.id,
            "bookingStaffSmId" to bookingStaffSm?.id,
            "bookingStaffBdoId" to bookingStaffBdo?.id,
            "bookingStaffTelecallerId" to bookingStaffTelecaller?.id,
            "bookIsAgainstVisit" to bookIsAgainstVisit.name,
            "bookDuplicate" to bookDuplicate.toString(),
            "payGstApplicable" to payGstApplicable.toString(),
            "payOtherApplicable" to payOtherApplicable.toString(),
            "staffSaveAs" to staffSaveAs.name,
        )
    }

    private fun applyFormState(map: Map<String, String?>) {
        if (map.isEmpty()) return
        draftSuppressSave = true
        try {
            fun et(field: android.widget.EditText?, key: String) {
                map[key]?.takeIf { it.isNotBlank() }?.let { field?.setText(it) }
            }
            fun tv(field: android.widget.TextView?, key: String) {
                map[key]?.takeIf { it.isNotBlank() }?.let { field?.text = it }
            }
            et(etClientMobile, "etClientMobile")
            tv(tvFormPhone, "tvFormClientPhone")
            tv(tvFormTitle, "tvFormClientTitle")
            et(etFormName, "etFormName")
            et(etFormFather, "etFormFather")
            tv(tvFormDob, "tvFormDob")
            tv(tvFormAnniversary, "tvFormAnniversary")
            tv(tvFormNationality, "tvFormNationality")
            et(etFormAltNumber, "etFormAltNumber")
            et(etFormWhatsApp, "etFormWhatsApp")
            et(etFormEmail, "etFormEmail")
            et(etFormHomeDoorNo, "etFormHomeDoorNo")
            et(etFormHomeStreet, "etFormHomeStreet")
            et(etFormHomeAddress, "etFormHomeAddress")
            et(etFormHomeAddressLine2, "etFormHomeAddressLine2")
            et(etFormPincode, "etFormPincode")
            et(etFormState, "etFormState")
            et(etFormDistrict, "etFormDistrict")
            et(etFormLocation, "etFormLocation")
            tv(tvProfProfession, "tvProfProfession")
            tv(tvProfDepartment, "tvProfDepartment")
            et(etProfOtherDepartment, "etProfOtherDepartment")
            et(etProfDesignation, "etProfDesignation")
            et(etProfIncome, "etProfIncome")
            et(etOfficeName, "etOfficeName")
            et(etOfficeEmail, "etOfficeEmail")
            et(etOfficeMobile, "etOfficeMobile")
            et(etOfficePhone, "etOfficePhone")
            et(etOfficeDoorNo, "etOfficeDoorNo")
            et(etOfficeStreet, "etOfficeStreet")
            et(etOfficeAddress, "etOfficeAddress")
            et(etOfficeAddressLine2, "etOfficeAddressLine2")
            et(etOfficeArea, "etOfficeArea")
            et(etOfficePincode, "etOfficePincode")
            tv(tvBookType, "tvBookType")
            bookConversionManualEntry =
                map["bookConversionManualEntry"]?.toBooleanStrictOrNull() ?: true
            et(etBookConversionProject, "etBookConversionProject")
            et(etBookConversionPlot, "etBookConversionPlot")
            et(etBookConversionCredit, "etBookConversionCredit")
            et(etBookConversionNotes, "etBookConversionNotes")
            et(etBookConversionSourceBooking, "etBookConversionSourceBooking")
            bookExchangeManualEntry =
                map["bookExchangeManualEntry"]?.toBooleanStrictOrNull() ?: true
            et(etBookExchangeProject, "etBookExchangeProject")
            et(etBookExchangePlot, "etBookExchangePlot")
            et(etBookExchangeExtent, "etBookExchangeExtent")
            et(etBookExchangeLookupProject, "etBookExchangeLookupProject")
            et(etBookExchangeLookupPlot, "etBookExchangeLookupPlot")
            et(etBookExchangeMobile, "etBookExchangeMobile")
            et(etBookExchangeSourceBooking, "etBookExchangeSourceBooking")
            et(etBookExchangeValue, "etBookExchangeValue")
            et(etBookExchangeNotes, "etBookExchangeNotes")
            tv(tvBookSource, "tvBookSource")
            et(etBookSourceName, "etBookSourceName")
            et(etBookSourceMobile, "etBookSourceMobile")
            et(etBookSecondaryCampaign, "etBookSecondaryCampaign")
            restoreBookingSourceManualKeys(map)
            et(etBookReferralBenefit, "etBookReferralBenefit")
            et(etBookCef, "etBookCef")
            tv(tvBookDate, "tvBookDate")
            tv(tvBookProject, "tvBookProject")
            tv(tvBookPlot, "tvBookPlot")
            tv(tvBookProperty, "tvBookProperty")
            tv(tvBookMode, "tvBookMode")
            et(etBookSvName, "etBookSvName")
            et(etBookSvMobile, "etBookSvMobile")
            et(etChargeBookingCost, "etChargeBookingCost")
            et(etChargeGuidelineValue, "etChargeGuidelineValue")
            et(etChargeSpecialConsideration, "etChargeSpecialConsideration")
            et(etChargeDiscountApprovedBy, "etChargeDiscountApprovedBy")
            et(etChargeScReason, "etChargeScReason")
            et(etChargeScValidity, "etChargeScValidity")
            et(etChargePromoOffers, "etChargePromoOffers")
            tv(tvChargePromoTnc, "tvChargePromoTnc")
            et(etChargePromoValue, "etChargePromoValue")
            et(etChargeOfferValidity, "etChargeOfferValidity")
            tv(tvPayPaymentMode, "tvPayPaymentMode")
            tv(tvPayLoanBank, "tvPayLoanBank")
            tv(tvPayLoanBranch, "tvPayLoanBranch")
            tv(tvPayPlan, "tvPayPlan")
            // Re-derive the plan state from the restored label so windows
            // and the request payload stay in sync with what's displayed.
            tvPayPlan?.text?.toString()?.substringBefore(" (")?.trim()
                ?.takeIf { it == "Regular" || it == "Flexi" || it == "Special" }
                ?.let { payPlan = it }
            et(etPayRegCharges, "etPayRegCharges")
            et(etPayGstAmount, "etPayGstAmount")
            et(etPayDocCharges, "etPayDocCharges")
            et(etPayPattaCharges, "etPayPattaCharges")
            et(etPayOtherCharges, "etPayOtherCharges")
            et(etPayAdvanceAmount, "etPayAdvanceAmount")
            et(etPayTransactionId, "etPayTransactionId")
            advanceProofStorageId = map["advanceProofStorageId"]?.takeIf { it.isNotBlank() }
            advanceProofFileName = map["advanceProofFileName"]?.takeIf { it.isNotBlank() }
            btnPayProofUpload?.setUploadedFileName(advanceProofFileName)
            et(etPayInstrumentNo, "etPayInstrumentNo")
            et(etPayBankName, "etPayBankName")
            et(etPayBankBranch, "etPayBankBranch")
            tv(tvPayInstrumentDate, "tvPayInstrumentDate")
            tv(tvPayAllotDate, "tvPayAllotDate")
            et(etPayAllotDue, "etPayAllotDue")
            tv(tvPay2Date, "tvPay2Date")
            et(etPay2Mode, "etPay2Mode")
            tv(tvPay3Date, "tvPay3Date")
            et(etPay3Mode, "etPay3Mode")
            tv(tvPay4Date, "tvPay4Date")
            et(etPay4Mode, "etPay4Mode")
            tv(tvPayPrefReg, "tvPayPrefReg")
            tv(tvStaffAvp, "tvStaffAvp")
            tv(tvStaffGm, "tvStaffGm")
            tv(tvStaffSm, "tvStaffSm")
            tv(tvStaffBdo, "tvStaffBdo")
            tv(tvStaffTelecaller, "tvStaffTelecaller")
            et(etStaffAadhar, "etStaffAadhar")
            aadhaarDocumentStorageId = map["aadhaarDocumentStorageId"]?.takeIf { it.isNotBlank() }
            aadhaarDocumentFileName = map["aadhaarDocumentFileName"]?.takeIf { it.isNotBlank() }
            btnStaffAadhaarUpload?.setUploadedFileName(aadhaarDocumentFileName)
            aadhaarBackDocumentStorageId = map["aadhaarBackDocumentStorageId"]?.takeIf { it.isNotBlank() }
            aadhaarBackDocumentFileName = map["aadhaarBackDocumentFileName"]?.takeIf { it.isNotBlank() }
            btnStaffAadhaarBackUpload?.setUploadedFileName(aadhaarBackDocumentFileName)
            et(etStaffPancard, "etStaffPancard")
            panDocumentStorageId = map["panDocumentStorageId"]?.takeIf { it.isNotBlank() }
            panDocumentFileName = map["panDocumentFileName"]?.takeIf { it.isNotBlank() }
            btnStaffPanUpload?.setUploadedFileName(panDocumentFileName)
            cefFormFrontDocumentStorageId = map["cefFormFrontDocumentStorageId"]?.takeIf { it.isNotBlank() }
            cefFormFrontDocumentFileName = map["cefFormFrontDocumentFileName"]?.takeIf { it.isNotBlank() }
            btnStaffCefFrontUpload?.setUploadedFileName(cefFormFrontDocumentFileName)
            cefFormBackDocumentStorageId = map["cefFormBackDocumentStorageId"]?.takeIf { it.isNotBlank() }
            cefFormBackDocumentFileName = map["cefFormBackDocumentFileName"]?.takeIf { it.isNotBlank() }
            btnStaffCefBackUpload?.setUploadedFileName(cefFormBackDocumentFileName)
            tv(tvStaffDocPrep, "tvStaffDocPrep")
            et(etStaffRefName1, "etStaffRefName1")
            et(etStaffRefMobile1, "etStaffRefMobile1")
            et(etStaffRefProf1, "etStaffRefProf1")
            et(etStaffRefName2, "etStaffRefName2")
            et(etStaffRefMobile2, "etStaffRefMobile2")
            et(etStaffRefProf2, "etStaffRefProf2")
            fun restoredStaff(idKey: String, labelKey: String): StaffData? {
                val id = map[idKey]?.takeIf { it.isNotBlank() } ?: return null
                return StaffData(
                    id = id,
                    name = map[labelKey]?.takeIf { it.isNotBlank() },
                    phone = null,
                    role = null,
                    designation = null,
                    status = null,
                    employeeId = null,
                    department = null,
                )
            }
            bookingStaffAvp = restoredStaff("bookingStaffAvpId", "tvStaffAvp")
            bookingStaffGm = restoredStaff("bookingStaffGmId", "tvStaffGm")
            bookingStaffSm = restoredStaff("bookingStaffSmId", "tvStaffSm")
            bookingStaffBdo = restoredStaff("bookingStaffBdoId", "tvStaffBdo")
            bookingStaffTelecaller = restoredStaff("bookingStaffTelecallerId", "tvStaffTelecaller")
            bookIsAgainstVisit = runCatching {
                YesNo.valueOf(map["bookIsAgainstVisit"].orEmpty())
            }.getOrDefault(YesNo.YES)
            bookDuplicate = map["bookDuplicate"]?.toBooleanStrictOrNull() ?: bookDuplicate
            payGstApplicable = map["payGstApplicable"]?.toBooleanStrictOrNull() ?: payGstApplicable
            payOtherApplicable = map["payOtherApplicable"]?.toBooleanStrictOrNull() ?: payOtherApplicable
            staffSaveAs = runCatching {
                SaveAs.valueOf(map["staffSaveAs"].orEmpty())
            }.getOrDefault(SaveAs.DRAFT)
            restoreBookingSelections(map)
            loadClientSourceOptions()
            refreshBookingTypeSections()
            groupProfDepartment?.visibility =
                if (tvProfProfession?.text?.toString() == "Salaried") View.VISIBLE else View.GONE
            groupProfOtherDepartment?.visibility =
                if (tvProfProfession?.text?.toString() == "Salaried" &&
                    tvProfDepartment?.text?.toString() == "Other"
                ) View.VISIBLE else View.GONE
            refreshBookingRadios()
            refreshPaymentToggles()
            refreshStaffSaveRadios()
            applySpecialConsiderationVisibility()
            applyAdvancePaymentVisibility()
            applyLoanAmountVisibility()
        } finally {
            draftSuppressSave = false
        }
    }

    /** Drafts persist view labels plus the selected project/plot ids.
     *  Rebuild the object state that submit (projectId/plotId) and the
     *  Special-plan gate depend on; drafts saved before the ids existed
     *  fall back to matching the restored labels against the live lists. */
    private fun restoreBookingSelections(map: Map<String, String?>) {
        if (bookingProject != null) return // live prefill (CP/SV flow) wins
        val projectLabel = map["tvBookProject"]?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals("Select Project", true) }
        val plotLabel = map["tvBookPlot"]?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals("Select Plot", true) }
        val projectId = map["bookingProjectId"]?.takeIf { it.isNotBlank() }
        val unitId = map["bookingUnitId"]?.takeIf { it.isNotBlank() }

        if (projectId != null) {
            bookingProject = MarketingProject(id = projectId, name = projectLabel)
            if (unitId != null) {
                // Availability was checked when the draft captured it and the
                // server re-validates on submit.
                bookingUnit = InventoryUnit(
                    id = unitId,
                    projectId = projectId,
                    unitNumber = plotLabel,
                    status = "available",
                )
            }
            resolveProjectSpecialPaymentFlag(projectId)
            // Replace the lightweight draft placeholders with the current
            // server objects. This restores minimum-advance validation and
            // also re-checks that the saved plot is still bookable.
            viewLifecycleOwner.lifecycleScope.launch {
                val projects = runCatching { api.getMarketingProjects(session.bearerToken) }
                    .getOrNull()?.takeIf { it.success }?.projects.orEmpty()
                val liveProject = projects.firstOrNull { it.id == projectId }
                if (!isAdded || bookingProject?.id != projectId) return@launch
                if (liveProject != null) {
                    bookingProject = liveProject
                    bookingProjectCache = projects.filter {
                        it.status?.trim()?.lowercase(Locale.US) == "ongoing"
                    }
                    updateMinimumAdvanceHint(liveProject)
                    if (liveProject.specialPaymentEnabled == null) {
                        resolveProjectSpecialPaymentFlag(liveProject.id)
                    } else {
                        ensurePaymentPlanAllowed()
                    }
                }
                if (unitId == null) return@launch
                val units = runCatching {
                    api.listInventoryUnits(session.bearerToken, projectId)
                }.getOrNull()?.takeIf { it.success }?.units.orEmpty()
                    .filter(::isAvailableForBooking)
                if (!isAdded || bookingProject?.id != projectId) return@launch
                bookingUnitCacheProjectId = projectId
                bookingUnitCache = units
                val liveUnit = units.firstOrNull { it.id == unitId }
                if (liveUnit != null) {
                    bookingUnit = liveUnit
                    tvBookPlot?.text = liveUnit.unitNumber ?: plotLabel ?: "Selected"
                } else {
                    bookingUnit = null
                    tvBookPlot?.text = "Select Plot"
                    showError("The plot saved in this draft is no longer available")
                }
            }
            return
        }

        if (projectLabel == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            val projects = bookingProjectCache.ifEmpty {
                runCatching { api.getMarketingProjects(session.bearerToken) }
                    .getOrNull()?.takeIf { it.success }?.projects.orEmpty()
            }
            if (projects.isNotEmpty()) bookingProjectCache = projects
            val project = projects.firstOrNull {
                it.name?.trim()?.equals(projectLabel, ignoreCase = true) == true
            } ?: return@launch
            if (!isAdded || bookingProject != null) return@launch
            bookingProject = project
            updateMinimumAdvanceHint(project)
            if (project.specialPaymentEnabled == null) {
                resolveProjectSpecialPaymentFlag(project.id)
            } else {
                ensurePaymentPlanAllowed()
            }
            if (plotLabel == null || bookingUnit != null) return@launch
            val units = runCatching {
                api.listInventoryUnits(session.bearerToken, project.id)
            }.getOrNull()?.takeIf { it.success }?.units.orEmpty()
                .filter(::isAvailableForBooking)
            val unit = units.firstOrNull {
                (it.unitNumber ?: it.id).trim().equals(plotLabel, ignoreCase = true)
            } ?: return@launch
            if (!isAdded || bookingUnit != null) return@launch
            bookingUnit = unit
            bookingUnitCacheProjectId = project.id
            bookingUnitCache = units
        }
    }

    private fun currentBookingSourceKey(): String =
        BookingDraftManager.buildSourceKey(
            cpVisitId = arguments?.getString(ARG_CP_VISIT_ID),
            siteVisitId = arguments?.getString(ARG_SITE_VISIT_ID),
            staffId = session.staffId,
            // A booking opened on a plot (layout map) keeps its own draft, so
            // an older "+" draft for another plot never mixes in.
            standalonePlotId = arguments?.getString(ARG_STANDALONE_UNIT_ID)
                ?.takeIf { isStandaloneBookingMode },
        )

    private fun scheduleDraftPushIfActive() {
        if (draftSuppressSave) return
        val manager = draftManager ?: return
        if (!isAdded) return
        val sourceKey = currentBookingSourceKey()
        val state = collectFormState()
        if (state.values.all { it.isNullOrBlank() }) return
        manager.push(
            bearerToken = session.bearerToken,
            sourceKey = sourceKey,
            sourceCpVisitId = arguments?.getString(ARG_CP_VISIT_ID),
            sourceSiteVisitId = arguments?.getString(ARG_SITE_VISIT_ID),
            draftJson = manager.encode(state),
        )
    }

    private fun attachDraftWatchers() {
        val watcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                scheduleDraftPushIfActive()
            }
        }
        val editTexts = listOf(
            etClientMobile, etFormName, etFormFather, etFormAltNumber,
            etFormWhatsApp, etFormEmail, etFormHomeDoorNo, etFormHomeStreet,
            etFormHomeAddress, etFormHomeAddressLine2, etFormPincode,
            etFormState, etFormDistrict, etFormLocation, etProfDesignation,
            etProfOtherDepartment, etProfIncome, etOfficeName, etOfficeEmail, etOfficeMobile,
            etOfficePhone, etOfficeDoorNo, etOfficeStreet, etOfficeAddress,
            etOfficeAddressLine2, etOfficeArea, etOfficePincode,
            etBookConversionProject, etBookConversionPlot, etBookConversionCredit,
            etBookConversionNotes, etBookConversionSourceBooking,
            etBookExchangeProject, etBookExchangePlot, etBookExchangeExtent,
            etBookExchangeLookupProject, etBookExchangeLookupPlot,
            etBookExchangeMobile, etBookExchangeSourceBooking,
            etBookExchangeValue, etBookExchangeNotes,
            etBookSourceName, etBookSourceMobile, etBookSecondaryCampaign, etBookReferralBenefit,
            etBookSvName, etBookSvMobile, etBookCef, etChargeBookingCost,
            etChargeGuidelineValue, etChargeSpecialConsideration,
            etChargeDiscountApprovedBy, etChargeScReason, etChargeScValidity,
            etChargePromoOffers, etChargePromoValue, etChargeOfferValidity,
            etPayRegCharges, etPayGstAmount, etPayDocCharges, etPayPattaCharges,
            etPayOtherCharges, etPayAdvanceAmount, etPayTransactionId,
            etPayInstrumentNo, etPayBankName, etPayBankBranch,
            etPayAllotDue, etPay2Mode,
            etPay3Mode, etPay4Mode, etStaffAadhar, etStaffPancard,
            etStaffRefName1, etStaffRefMobile1, etStaffRefProf1,
            etStaffRefName2, etStaffRefMobile2, etStaffRefProf2,
        )
        editTexts.forEach { it?.addTextChangedListener(watcher) }
    }

    private fun restoreDraftIfAny() {
        val manager = draftManager ?: return
        val sourceKey = currentBookingSourceKey()
        viewLifecycleOwner.lifecycleScope.launch {
            val snapshot = manager.restore(session.bearerToken, sourceKey) ?: return@launch
            if (!isAdded || draftRestoreApplied) return@launch
            draftRestoreApplied = true
            applyFormState(manager.decode(snapshot.draftJson))
            // Bump the "AI prefill already happened" flag so the AI
            // analysis prefill that runs after lookup doesn't overwrite
            // the operator's saved typing.
            com.manjugroups.m_connect.ui.common.AppToast.makeText(
                requireContext(),
                "Resumed your draft from " +
                    java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
                        .format(java.util.Date(snapshot.updatedAt)),
                com.manjugroups.m_connect.ui.common.AppToast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun clearDraftAfterSubmit() {
        val manager = draftManager ?: return
        manager.clear(session.bearerToken, currentBookingSourceKey())
    }

    private fun nextSubTab(current: BookingSub): BookingSub = when (current) {
        BookingSub.CLIENT -> BookingSub.BOOKING
        BookingSub.PROFESSIONAL, BookingSub.OFFICE -> BookingSub.BOOKING
        BookingSub.BOOKING -> BookingSub.STAFF
        BookingSub.CHARGES, BookingSub.PAYMENT -> BookingSub.STAFF
        BookingSub.STAFF -> BookingSub.STAFF
    }

    private fun previousSubTab(current: BookingSub): BookingSub? = when (current) {
        BookingSub.STAFF -> BookingSub.BOOKING
        BookingSub.BOOKING, BookingSub.PROFESSIONAL, BookingSub.OFFICE -> BookingSub.CLIENT
        BookingSub.CLIENT, BookingSub.CHARGES, BookingSub.PAYMENT -> null
    }

    private fun goBackInBookingFlow() {
        if (activeOutcome != Outcome.BOOKING) return
        val previous = previousSubTab(bookingSub)
        if (previous == null) {
            dismissAllowingStateLoss()
            return
        }
        bookingSub = previous
        bookingStep = BookingStep.CLIENT_FORM
        renderState()
    }

    private fun clearBookingForm() {
        if (!isStandaloneBookingMode) return
        listOf(
            etClientMobile, tvFormPhone as? EditText, etFormName, etFormFather,
            etFormAltNumber, etFormWhatsApp, etFormEmail, etFormHomeDoorNo,
            etFormHomeStreet, etFormHomeAddress, etFormHomeAddressLine2,
            etFormPincode, etFormState, etFormDistrict, etFormLocation,
            etProfDesignation, etProfOtherDepartment, etProfIncome, etOfficeName, etOfficeEmail,
            etOfficeMobile, etOfficePhone, etOfficeDoorNo, etOfficeStreet,
            etOfficeAddress, etOfficeAddressLine2, etOfficeArea, etOfficePincode,
            etBookConversionProject, etBookConversionPlot, etBookConversionCredit,
            etBookConversionNotes, etBookConversionSourceBooking,
            etBookExchangeProject, etBookExchangePlot, etBookExchangeExtent,
            etBookExchangeLookupProject, etBookExchangeLookupPlot,
            etBookExchangeMobile, etBookExchangeSourceBooking,
            etBookExchangeValue, etBookExchangeNotes,
            etBookSourceName, etBookSourceMobile, etBookSecondaryCampaign, etBookReferralBenefit,
            etBookSvName, etBookSvMobile, etBookCef,
            etChargeBookingCost, etChargeGuidelineValue, etChargeSpecialConsideration,
            etChargeDiscountApprovedBy, etChargeScReason, etChargeScValidity,
            etChargePromoOffers, etChargePromoValue, etChargeOfferValidity,
            etPayRegCharges, etPayGstAmount, etPayDocCharges, etPayPattaCharges,
            etPayOtherCharges, etPayLoanAmount, etPayTransactionId,
            etPayInstrumentNo, etPayBankName, etPayBankBranch,
            etPayAdvanceAmount, etPayAllotDue, etPay2Mode, etPay3Mode, etPay4Mode,
            etStaffAadhar, etStaffPancard, etStaffRefName1, etStaffRefMobile1,
            etStaffRefProf1, etStaffRefName2, etStaffRefMobile2, etStaffRefProf2,
        ).forEach { it?.setText("") }
        listOf(
            tvFormTitle, tvFormDob, tvFormAnniversary, tvFormNationality,
            tvProfProfession, tvProfDepartment, tvBookType, tvBookSource, tvBookProject,
            tvBookPlot, tvBookProperty, tvBookMode, tvChargePromoTnc,
            tvPayPaymentMode, tvPayLoanBank, tvPayLoanBranch,
            tvPayInstrumentDate, tvPayAllotDate, tvPay2Date, tvPay3Date,
            tvPay4Date, tvPayPrefReg, tvStaffAvp, tvStaffGm, tvStaffSm,
            tvStaffBdo, tvStaffTelecaller, tvStaffDocPrep,
        ).forEach { it?.text = "" }
        tvBookDate?.text = SimpleDateFormat("dd/MM/yyyy", Locale.US)
            .format(Calendar.getInstance().time)
        bookingProject = null
        bookingUnit = null
        bookingStaffAvp = null
        bookingStaffGm = null
        bookingStaffSm = null
        bookingStaffBdo = null
        bookingStaffTelecaller = null
        prefilledLeadId = null
        lastLookedUpBookingPhone = null
        lastEnrichedBookingPincode = null
        lastBookingPrefillKey = null
        bookingGstPercent = null
        bookConversionManualEntry = true
        bookExchangeManualEntry = true
        bookIsAgainstVisit = YesNo.YES
        bookDuplicate = false
        payGstApplicable = true
        payOtherApplicable = true
        payPlan = "Regular"
        plotPrefillSpecialPayment = false
        plotScheduleMaxDays = 0
        projectDetailSpecialPayment = false
        clientImageStorageId = null
        clientImageFileName = null
        clientImageLocalUri = null
        advanceProofStorageId = null
        advanceProofFileName = null
        aadhaarDocumentStorageId = null
        aadhaarDocumentFileName = null
        aadhaarBackDocumentStorageId = null
        aadhaarBackDocumentFileName = null
        panDocumentStorageId = null
        panDocumentFileName = null
        cefFormFrontDocumentStorageId = null
        cefFormFrontDocumentFileName = null
        cefFormBackDocumentStorageId = null
        cefFormBackDocumentFileName = null
        btnPayProofUpload?.setUploadedFileName(null)
        btnStaffAadhaarUpload?.setUploadedFileName(null)
        btnStaffAadhaarBackUpload?.setUploadedFileName(null)
        btnStaffPanUpload?.setUploadedFileName(null)
        btnStaffCefFrontUpload?.setUploadedFileName(null)
        btnStaffCefBackUpload?.setUploadedFileName(null)
        renderClientImage()
        staffSaveAs = SaveAs.DRAFT
        bookingSub = BookingSub.CLIENT
        bookingStep = BookingStep.CLIENT_FORM
        applyEditModeToFields(true)
        refreshBookingRadios()
        refreshBookingTypeSections()
        refreshPaymentToggles()
        applySpecialConsiderationVisibility()
        applyAdvancePaymentVisibility()
        applyLoanAmountVisibility()
        refreshStaffSaveRadios()
        resetBookingSourceAutoMapping()
        clearError()
        renderState()
        toastSafe("Booking form cleared")
    }

    // ---- Pickers ----------------------------------------------------
    /**
     * Toggles the conditional "Loan Amount Required" field below the
     * Customer Payment Category dropdown. Visible only when the
     * picked category starts with "B" (Loan Customer); otherwise the
     * label + input row collapse and the typed value is dropped on
     * submit. Mirrors the same conditional on the web Booking form.
     */
    private fun applyLoanAmountVisibility() {
        val isLoanCustomer = parseCustomerPaymentCategory(tvPayPaymentMode?.text) == "B"
        val vis = if (isLoanCustomer) View.VISIBLE else View.GONE
        lblPayLoanAmount?.visibility = vis
        rowPayLoanAmount?.visibility = vis
        lblPayLoanBank?.visibility = vis
        rowPayLoanBank?.visibility = vis
        lblPayLoanBranch?.visibility = vis
        rowPayLoanBranch?.visibility = vis
        if (!isLoanCustomer) {
            etPayLoanAmount?.text?.clear()
            tvPayLoanBank?.text = ""
            tvPayLoanBranch?.text = ""
        }
    }

    private fun applySpecialConsiderationVisibility() {
        val visible = (numberOrNull(etChargeSpecialConsideration?.text) ?: 0.0) > 0.0
        val state = if (visible) View.VISIBLE else View.GONE
        listOf(
            R.id.lblChargeDiscountApprovedBy,
            R.id.rowChargeDiscountApprovedBy,
            R.id.lblChargeScReason,
            R.id.rowChargeScReason,
            R.id.lblChargeScValidity,
            R.id.rowChargeScValidity,
        ).forEach { id -> view?.findViewById<View>(id)?.visibility = state }
        if (!visible) {
            etChargeDiscountApprovedBy?.text?.clear()
            etChargeScReason?.text?.clear()
            etChargeScValidity?.text?.clear()
        }
    }

    private fun applyAdvancePaymentVisibility() {
        val mode = textOrNull(tvBookMode?.text)?.uppercase(Locale.US).orEmpty()
        groupPayDigitalProof?.visibility =
            if (mode in setOf("UPI", "NEFT", "RTGS")) View.VISIBLE else View.GONE
        groupPayInstrument?.visibility =
            if (mode in setOf("CHEQUE", "DD")) View.VISIBLE else View.GONE
        lblPayInstrumentNo?.text = if (mode == "DD") "DD No *" else "Cheque No *"
    }

    /**
     * Pulls the leading category letter ("A" / "B" / "C") out of the
     * picker's display label (e.g. "B - Loan Customer" → "B"). Returns
     * null when the text doesn't start with a recognised letter — keeps
     * old picker values written by previous mobile builds from getting
     * forced into the union.
     */
    private fun parseCustomerPaymentCategory(text: CharSequence?): String? {
        val raw = text?.toString()?.trim().orEmpty()
        if (raw.length < 1) return null
        return when (raw[0].uppercaseChar()) {
            'A' -> "A"
            'B' -> "B"
            'C' -> "C"
            else -> null
        }
    }

    private fun picker(title: String, items: List<String>, onPicked: (String) -> Unit) {
        SearchableSelectionDialog.show(
            context = requireContext(),
            title = title,
            options = items.map { SearchableOption(item = it, title = it) },
            emptyMessage = "No options found",
        ) {
            onPicked(it)
            // Every picker selection contributes to the draft so the
            // booking form survives an app crash mid-flow. Centralised
            // here so we don't have to wire each rowBookType /
            // rowBookProperty / rowChargePromoTnc / etc. individually.
            scheduleDraftPushIfActive()
        }
    }

    private fun pickDate(
        target: TextView?,
        format: String = "dd/MM/yyyy",
        maxDateMillis: Long? = null,
        minDateMillis: Long? = null,
        afterPicked: (() -> Unit)? = null,
    ) {
        val cal = Calendar.getInstance()
        val raw = target?.text?.toString()?.trim().orEmpty()
        listOf("yyyy-MM-dd", "dd/MM/yyyy", "dd-MM-yyyy").firstNotNullOfOrNull { pattern ->
            runCatching { SimpleDateFormat(pattern, Locale.US).parse(raw) }.getOrNull()
        }?.let { cal.time = it }
        android.app.DatePickerDialog(
            requireContext(),
            { _, year, month, day ->
                cal.set(year, month, day)
                target?.text = SimpleDateFormat(format, Locale.US).format(cal.time)
                afterPicked?.invoke()
                // Same draft-capture story as picker() above — date
                // edits land in the snapshot without per-callsite
                // wiring.
                scheduleDraftPushIfActive()
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH),
        ).apply {
            maxDateMillis?.let { datePicker.maxDate = it }
            minDateMillis?.let { datePicker.minDate = it }
        }.show()
    }

    private fun pickTime(target: TextView?) {
        val cal = Calendar.getInstance()
        android.app.TimePickerDialog(
            requireContext(),
            { _, hour, minute ->
                target?.text = EditableTimeFormat.fromPicker(hour, minute).second
            },
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            false,
        ).show()
    }

    // ---- Booking picker helpers --------------------------------------
    private fun pickBookingProject() {
        if (bookingProjectCache.isNotEmpty()) {
            showBookingProjectPicker(bookingProjectCache)
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = api.getMarketingProjects(session.bearerToken)
                if (!resp.success || resp.projects.isEmpty()) {
                    showError(resp.error ?: "No projects available")
                    return@launch
                }
                val ongoing = resp.projects.filter {
                    it.status?.trim()?.lowercase(Locale.US) == "ongoing"
                }
                if (ongoing.isEmpty()) {
                    showError("No ongoing projects available")
                    return@launch
                }
                bookingProjectCache = ongoing
                showBookingProjectPicker(ongoing)
            } catch (e: Exception) {
                showError(e.message ?: "Failed to load projects")
            }
        }
    }

    private fun showBookingProjectPicker(items: List<MarketingProject>) {
        SearchableSelectionDialog.show(
            context = requireContext(),
            title = "Select project",
            options = items.map { p ->
                SearchableOption(
                    item = p,
                    title = p.name ?: "Unnamed project",
                    subtitle = listOfNotNull(p.location, p.status).joinToString(" • ")
                        .takeIf { it.isNotBlank() },
                    keywords = listOfNotNull(p.id, p.scope, p.location, p.status).joinToString(" "),
                )
            },
            emptyMessage = "No projects found",
        ) { project -> selectBookingProject(project) }
    }

    /** A project chosen in the picker or mapped from the visit source. */
    private fun selectBookingProject(project: MarketingProject) {
        bookingProject = project
        bookingUnit = null
        bookingUnitCacheProjectId = null
        bookingUnitCache = emptyList()
        lastBookingPrefillKey = null
        bookingGstPercent = null
        tvBookProject?.text = project.name ?: "Selected"
        tvBookPlot?.text = "Select Plot"
        if (!project.scope.isNullOrBlank()) {
            tvBookProperty?.text = project.scope
        } else {
            tvBookProperty?.text = "Select Type"
        }
        if (!project.promoOffer.isNullOrBlank()) {
            etChargePromoOffers?.setText(project.promoOffer)
        }
        project.projectOfferValue?.takeIf { it.isFinite() }?.let { offerVal ->
            val rounded = kotlin.math.round(offerVal)
            val str = if (kotlin.math.abs(offerVal - rounded) < 0.01) rounded.toLong().toString()
            else String.format(Locale.US, "%.2f", offerVal)
            etChargePromoValue?.setText(str)
        }
        if (!project.projectOfferTerms.isNullOrBlank()) {
            tvChargePromoTnc?.text = project.projectOfferTerms
        }
        updateMinimumAdvanceHint(project)
        // A different project may not allow the Special plan.
        plotPrefillSpecialPayment = false
        projectDetailSpecialPayment = false
        ensurePaymentPlanAllowed()
        // Older backends trim the flag out of the picker rows — resolve
        // it from the raw project doc.
        if (project.specialPaymentEnabled == null) {
            resolveProjectSpecialPaymentFlag(project.id)
        }
        // Web parity: the Client Source list follows the chosen project.
        loadClientSourceOptions()
    }

    private fun updateMinimumAdvanceHint(project: MarketingProject?) {
        val min = project?.minimumAdvanceAmount ?: 0.0
        val safeMin = if (min.isFinite()) min else 0.0
        tvPayMinimumAdvance?.text = String.format(
            Locale.US,
            "Project minimum: ₹%,.0f. Higher advance is allowed.",
            safeMin,
        )
    }

    private fun pickBookingUnit() {
        if (!isAdded) return
        val project = bookingProject
        if (project == null) {
            showError("Select project first")
            return
        }
        try {
            if (bookingUnitCacheProjectId == project.id && bookingUnitCache.isNotEmpty()) {
                showBookingUnitPicker(bookingUnitCache)
                return
            }
        } catch (e: Exception) {
            Log.e("BookingPlot", "Crash showing cached unit picker", e)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = api.listInventoryUnits(
                    token = session.bearerToken,
                    projectId = project.id,
                )
                if (!isAdded) return@launch
                if (!resp.success) {
                    showError(resp.error ?: "Failed to load plots")
                    return@launch
                }
                val available = resp.units.filter(::isAvailableForBooking)
                if (available.isEmpty()) {
                    showError("No available plots in this project")
                    return@launch
                }
                bookingUnitCacheProjectId = project.id
                bookingUnitCache = available
                showBookingUnitPicker(available)
            } catch (e: Exception) {
                Log.e("BookingPlot", "Crash in pickBookingUnit network", e)
                try { showError(e.message ?: "Failed to load plots") } catch (_: Exception) {}
            }
        }
    }

    private fun showBookingUnitPicker(items: List<InventoryUnit>) {
        val ctx = context ?: return
        val safeOptions = try {
            items.map { unit ->
                val title = unit.unitNumber ?: unit.id
                val subtitle = listOfNotNull(
                    if (unit.heldByMe == true) {
                        listOfNotNull("Held by you", unit.holdCustomerName?.takeIf { it.isNotBlank() })
                            .joinToString(" · ")
                    } else null,
                    unit.unitType,
                    unit.facing?.let { "Facing $it" },
                    unit.area?.takeIf { it.isFinite() }?.let { "${it.toInt()} sqft" },
                    unit.priceSnapshot?.takeIf { it.isFinite() }?.let { "₹${it.toLong()}" },
                ).joinToString(" • ").takeIf { it.isNotBlank() }
                SearchableOption(
                    item = unit,
                    title = title,
                    subtitle = subtitle,
                    keywords = listOfNotNull(unit.id, unit.block, unit.dimensions, unit.rawStatus)
                        .joinToString(" "),
                )
            }
        } catch (e: Exception) {
            Log.e("BookingPlot", "Failed to build plot options", e)
            showError("Failed to display plots: ${e.message}")
            return
        }
        SearchableSelectionDialog.show(
            context = ctx,
            title = "Select plot",
            options = safeOptions,
            emptyMessage = "No plots found",
        ) { unit ->
            try {
                if (!isAvailableForBooking(unit)) {
                    showError("Selected plot is no longer available")
                    return@show
                }
                bookingUnit = unit
                tvBookPlot?.text = unit.unitNumber ?: unit.id
                bookingPropertyType(unit.plotType)?.let { tvBookProperty?.text = it }
                    ?: bookingPropertyType(unit.unitType)?.let { tvBookProperty?.text = it }
                if (unit.heldByMe == true) {
                    prefillBookingClientFromMap(unit.holdCustomerPhone, unit.holdCustomerName)
                }
                loadBookingPlotPrefill(force = true)
            } catch (e: Exception) {
                Log.e("BookingPlot", "Crash in plot onSelected callback", e)
                try { showError("Error selecting plot: ${e.message}") } catch (_: Exception) {}
            }
        }
    }

    // Web parity: free plots plus the plots this staff holds on the layout map.
    private fun isAvailableForBooking(unit: InventoryUnit): Boolean =
        unit.status?.trim()?.equals("available", ignoreCase = true) == true ||
            unit.rawStatus?.trim()?.equals("available", ignoreCase = true) == true ||
            unit.heldByMe == true

    private fun loadBookingPlotPrefill(force: Boolean = false) {
        val unit = bookingUnit ?: return
        val key = "${unit.id}:${bookingDateForApi().orEmpty()}"
        if (!force && key == lastBookingPrefillKey) return
        lastBookingPrefillKey = key
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = api.getBookingPlotPrefill(
                    token = session.bearerToken,
                    plotId = unit.id,
                    bookingDate = bookingDateForApi(),
                )
                if (!isAdded) return@launch
                if (!resp.success) {
                    showError(resp.error ?: "Failed to load plot finance details")
                    return@launch
                }
                applyBookingPlotPrefill(resp)
            } catch (e: Exception) {
                Log.e("BookingPlot", "Crash in loadBookingPlotPrefill", e)
                try { showError(e.message ?: "Failed to load plot finance details") } catch (_: Exception) {}
            }
        }
    }

    private fun applyBookingPlotPrefill(resp: BookingPlotPrefillResponse) {
        try {
            bookingGstPercent = resp.project?.gstPercent
            plotPrefillSpecialPayment = resp.project?.specialPaymentEnabled == true
            resp.project?.let { prefillProject ->
                bookingProject = bookingProject?.copy(
                    specialPaymentEnabled = bookingProject?.specialPaymentEnabled
                        ?: prefillProject.specialPaymentEnabled,
                    minimumAdvanceAmount = bookingProject?.minimumAdvanceAmount
                        ?: prefillProject.minimumAdvanceAmount,
                    allotmentDueDays = bookingProject?.allotmentDueDays
                        ?: prefillProject.allotmentDueDays,
                )
                bookingProject?.let(::updateMinimumAdvanceHint)
            }
            plotScheduleMaxDays = resp.schedules.orEmpty()
                .mapNotNull { it.daysFromBooking?.toInt() }
                .maxOrNull()
                ?: 0
            ensurePaymentPlanAllowed()
            if (resp.project?.specialPaymentEnabled == null) {
                resolveProjectSpecialPaymentFlag(resp.project?.id ?: bookingProject?.id)
            }
            val fields = resp.fields
            fun money(value: Double?): String? {
                if (value == null || !value.isFinite()) return null
                val rounded = kotlin.math.round(value)
                return if (kotlin.math.abs(value - rounded) < 0.01) rounded.toLong().toString()
                else String.format(Locale.US, "%.2f", value)
            }
            fun setMoney(field: EditText?, value: Double?) {
                val str = money(value) ?: return
                if (field?.text?.toString() != str) {
                    field?.setText(str)
                }
            }
            fun setDate(field: TextView?, iso: String?) {
                val parsed = dateTextForApi(iso) ?: return
                val date = runCatching {
                    SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(parsed)
                }.getOrNull() ?: return
                field?.text = SimpleDateFormat("dd/MM/yyyy", Locale.US).format(date)
            }

            isUpdatingFields = true
            try {
                setMoney(etChargeBookingCost, fields?.bookingCost)
                setMoney(etChargeGuidelineValue, fields?.guidelineValue)
                setMoney(etPayRegCharges, fields?.registrationCharges)
                setMoney(etPayGstAmount, fields?.gstAmount)
                setMoney(etPayDocCharges, fields?.documentCharges)
                setMoney(etPayPattaCharges, fields?.pattaCharges)
                setMoney(etPayOtherCharges, fields?.otherCharges)
                setMoney(etPayAdvanceAmount, fields?.advanceAmount)
                setMoney(etPayAllotDue, fields?.allotmentDueAmount)
                setDate(tvPayAllotDate, fields?.allotmentDueDate)

                val proj = resp.project
                if (proj != null) {
                    if (!proj.promoOffer.isNullOrBlank()) {
                        etChargePromoOffers?.setText(proj.promoOffer)
                    }
                    if (proj.projectOfferValue != null && proj.projectOfferValue.isFinite()) {
                        setMoney(etChargePromoValue, proj.projectOfferValue)
                    }
                    if (!proj.projectOfferTerms.isNullOrBlank()) {
                        tvChargePromoTnc?.text = proj.projectOfferTerms
                    }
                }

                val schedules = resp.schedules ?: emptyList()
                schedules.getOrNull(0)?.let {
                    setMoney(etPay2Mode, it.amount)
                    setDate(tvPay2Date, it.dueDate)
                }
                schedules.getOrNull(1)?.let {
                    setMoney(etPay3Mode, it.amount)
                    setDate(tvPay3Date, it.dueDate)
                }
                schedules.getOrNull(2)?.let {
                    setMoney(etPay4Mode, it.amount)
                    setDate(tvPay4Date, it.dueDate)
                }
            } finally {
                isUpdatingFields = false
            }
            recomputeBookingFinanceDerivedFields()
            tvPlotPrefillStatus?.visibility = View.VISIBLE
            if (isAdded) {
                toastSafe("Plot pricing filled from project settings")
            }
        } catch (e: Exception) {
            Log.e("BookingPlot", "Crash in applyBookingPlotPrefill", e)
            try { showError("Error applying plot details: ${e.message}") } catch (_: Exception) {}
        }
    }

    private fun recomputeBookingFinanceDerivedFields() {
        if (isUpdatingFields) return
        updateExchangeBalance()

        // Recalculate GST if applicable
        val gstPercent = bookingGstPercent
        if (payGstApplicable && gstPercent != null && gstPercent.isFinite()) {
            val bookingCost = numberOrNull(etChargeBookingCost?.text)
            val guidelineValue = numberOrNull(etChargeGuidelineValue?.text)
            if (bookingCost != null && guidelineValue != null) {
                val specialConsideration = numberOrNull(etChargeSpecialConsideration?.text) ?: 0.0
                val agreedAmount = bookingCost - specialConsideration
                val taxable = agreedAmount - guidelineValue
                if (taxable > 0) {
                    val calcGst = kotlin.math.round((taxable * gstPercent) / 100).toLong().toString()
                    if (etPayGstAmount?.text?.toString() != calcGst) {
                        isUpdatingFields = true
                        try {
                            etPayGstAmount?.setText(calcGst)
                        } finally {
                            isUpdatingFields = false
                        }
                    }
                }
            }
        }

        // Update Client Payable Summary Card (iOS Parity)
        val bookingCost = numberOrNull(etChargeBookingCost?.text) ?: 0.0
        val finance = bookingFinanceSnapshot()
        val agreed = finance.agreedAmount
        val gstVal = if (payGstApplicable) (numberOrNull(etPayGstAmount?.text) ?: 0.0) else 0.0
        val regVal = numberOrNull(etPayRegCharges?.text) ?: 0.0
        val docVal = numberOrNull(etPayDocCharges?.text) ?: 0.0
        val pattaVal = numberOrNull(etPayPattaCharges?.text) ?: 0.0
        val otherVal = if (payOtherApplicable) (numberOrNull(etPayOtherCharges?.text) ?: 0.0) else 0.0

        val totalPayable = finance.totalPayable
        val minAdvance = bookingProject?.minimumAdvanceAmount ?: 0.0
        val advanceEntered = numberOrNull(etPayAdvanceAmount?.text) ?: 0.0
        val balanceAfterAdvance = finance.payable.customerBalanceAfterAdvance

        fun fmt(d: Double): String = String.format(Locale.US, "₹%,.0f", if (d.isFinite()) d else 0.0)

        tvSummaryLandCost?.text = fmt(agreed)
        tvSummaryGst?.text = fmt(gstVal)
        tvSummaryRegCharges?.text = fmt(regVal)
        tvSummaryDocCharges?.text = fmt(docVal)
        tvSummaryPattaCharges?.text = fmt(pattaVal)
        tvSummaryOtherCharges?.text = fmt(otherVal)
        tvSummaryTotalPayable?.text = fmt(totalPayable)
        tvSummaryMinAdvance?.text = fmt(minAdvance)
        tvSummaryAdvanceEntered?.text = fmt(advanceEntered)
        tvSummaryBalanceAfterAdvance?.text = fmt(balanceAfterAdvance)

        cardClientPayableSummary?.visibility = if (totalPayable > 0 || bookingCost > 0) View.VISIBLE else View.GONE
    }

    private fun pickBookingStaff(
        title: String,
        roleKey: String,
        onPicked: (StaffData) -> Unit,
    ) {
        val isGm = roleKey == "gm"
        if (bookingStaffCache.isNotEmpty() && (!isGm || bookingGmRuleLoader.cached != null)) {
            showBookingStaffPicker(title, filterBookingStaff(roleKey, bookingStaffCache, bookingGmRuleLoader.cached), onPicked)
            return
        }
        val scope = viewLifecycleOwner.lifecycleScope
        // Only the GM picker needs the rule; it loads alongside the staff list.
        val gmRule = if (isGm) bookingGmRuleLoader.load(scope) else null
        scope.launch {
            try {
                if (bookingStaffCache.isEmpty()) {
                    val resp = api.getStaff(session.bearerToken, status = "active")
                    bookingStaffCache = resp.staff
                }
                val rule = gmRule?.await()
                showBookingStaffPicker(title, filterBookingStaff(roleKey, bookingStaffCache, rule), onPicked)
            } catch (e: Exception) {
                showError(e.message ?: "Failed to load staff")
            }
        }
    }

    private fun filterBookingStaff(
        roleKey: String,
        items: List<StaffData>,
        gmTemplateRule: com.manjugroups.m_connect.network.BookingGmTemplateRule?,
    ): List<StaffData> {
        // General Manager: only staff on the GM or AVP IAM template, like the
        // web (all staff if the rule could not be loaded). The other booking
        // role pickers (BDO / AVP / Senior Manager / Telecaller) still show ALL
        // active staff, same as the SV role pickers.
        if (roleKey == "gm") return BookingSourceRules.gmPickerStaff(items, gmTemplateRule)
        return items
    }

    private fun showBookingStaffPicker(
        title: String,
        items: List<StaffData>,
        onPicked: (StaffData) -> Unit,
    ) {
        if (items.isEmpty()) {
            showError("No staff found")
            return
        }
        SearchableSelectionDialog.show(
            context = requireContext(),
            title = title,
            options = items.map { staff ->
                SearchableOption(
                    item = staff,
                    title = staff.name ?: "Unnamed staff",
                    subtitle = listOfNotNull(staff.designation, staff.department, staff.employeeId)
                        .joinToString(" • ").takeIf { it.isNotBlank() },
                    keywords = listOfNotNull(staff.phone, staff.role, staff.status).joinToString(" "),
                )
            },
            emptyMessage = "No staff found",
        ) { onPicked(it) }
    }

    // ---- Site Visit helpers -----------------------------------------
    private fun setTravelMode(mode: String) {
        svTravelMode = mode
        groupSvPickupTime?.visibility = if (mode == "cab") View.VISIBLE else View.GONE
        // Active button gets the gradient blue + white text; the other goes
        // back to outlined.
        val ctx = context ?: return
        val ownActive = mode == "own_vehicle"
        btnSvTravelOwn?.setBackgroundResource(
            if (ownActive) R.drawable.bg_outcome_segment_active
            else R.drawable.bg_outcome_segment_inactive
        )
        btnSvTravelOwn?.setTextColor(
            if (ownActive) Color.WHITE else Color.parseColor("#475467")
        )
        btnSvTravelCab?.setBackgroundResource(
            if (!ownActive) R.drawable.bg_outcome_segment_active
            else R.drawable.bg_outcome_segment_inactive
        )
        btnSvTravelCab?.setTextColor(
            if (!ownActive) Color.WHITE else Color.parseColor("#475467")
        )
    }

    private fun pickSvProject() {
        if (svProjectCache.isNotEmpty()) {
            showSvProjectPicker(svProjectCache)
            return
        }
        // Lazy-load on first tap; subsequent taps hit the cache.
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = api.getMarketingProjects(session.bearerToken)
                if (!resp.success || resp.projects.isEmpty()) {
                    showError(resp.error ?: "No projects available")
                    return@launch
                }
                svProjectCache = resp.projects
                showSvProjectPicker(resp.projects)
            } catch (e: Exception) {
                showError(e.message ?: "Failed to load projects")
            }
        }
    }

    private fun showSvProjectPicker(items: List<MarketingProject>) {
        SearchableSelectionDialog.show(
            context = requireContext(),
            title = "Select project",
            // Site visits are scheduled only against ongoing projects.
            options = items.ongoingOnly().map { p ->
                SearchableOption(
                    item = p,
                    title = p.name ?: "Unnamed project",
                    subtitle = listOfNotNull(p.location, p.status).joinToString(" • ").takeIf { it.isNotBlank() },
                    keywords = listOfNotNull(p.id, p.scope, p.location, p.status).joinToString(" "),
                )
            },
            emptyMessage = "No projects found",
        ) { project ->
            svProject = project
            tvSvProject?.text = project.name ?: "Selected"
        }
    }

    private fun pickSvStaff(title: String, onPicked: (StaffData) -> Unit) {
        // Sales-marketing + telesales staff are the eligible pool — same
        // filter the legacy convert flow used.
        if (svStaffCache.isNotEmpty()) {
            showSvStaffPicker(title, svStaffCache, onPicked)
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // Show ALL active staff in the SV role pickers (Site Incharge /
                // HOD / AVP / GM / Senior Manager), not just sales/telesales — the
                // assigner should be able to pick any staff regardless of dept.
                val resp = api.getStaff(session.bearerToken, status = "active")
                val filtered = resp.staff
                if (filtered.isEmpty()) {
                    showError("No staff found")
                    return@launch
                }
                svStaffCache = filtered
                showSvStaffPicker(title, filtered, onPicked)
            } catch (e: Exception) {
                showError(e.message ?: "Failed to load staff")
            }
        }
    }

    /**
     * The Sales-Ownership hierarchy levels in ascending order.
     * INCHARGE → HOD → AVP → GM → SM. When the operator picks a staff
     * at level N, we walk up the reportingTo chain and fill any EMPTY
     * slots above. Already-filled slots are never overwritten — that
     * preserves any manual override the operator made above the level
     * they're currently editing.
     */
    private enum class SvHierarchyLevel { INCHARGE, HOD, AVP, GM, SM }

    /**
     * Auto-fills the Sales-Ownership pickers above `startLevel` by
     * walking up the picked staff's reportingTo chain. Mirrors the
     * web's effect in `app/marketing/site-visits/page.tsx:419-426`
     * (HOD = Incharge.reportingTo) and extends it the rest of the way
     * up (HOD → AVP → GM → SM) so the operator only has to pick the
     * bottom of the chain and the rest snaps into place.
     *
     * Resolution order for each step:
     *   1. svStaffCache (already loaded by the SV picker) — instant
     *   2. api.getStaffDetail(reportingToId) — for senior staff that
     *      fall outside the sales/telesales department filter and
     *      aren't in the cache
     *
     * The chain stops at the first link with no reportingToId OR when
     * a senior detail fetch fails (best-effort — operator can still
     * fill any remaining levels manually).
     */
    private fun autoFillSvHierarchyFrom(picked: StaffData, startLevel: SvHierarchyLevel) {
        viewLifecycleOwner.lifecycleScope.launch {
            var current: StaffData = picked
            var level = startLevel
            while (true) {
                val nextLevel = when (level) {
                    SvHierarchyLevel.INCHARGE -> SvHierarchyLevel.HOD
                    SvHierarchyLevel.HOD -> SvHierarchyLevel.AVP
                    SvHierarchyLevel.AVP -> SvHierarchyLevel.GM
                    SvHierarchyLevel.GM -> SvHierarchyLevel.SM
                    SvHierarchyLevel.SM -> return@launch
                }
                val reportingToId = current.reportingToId?.takeIf { it.isNotBlank() }
                    ?: current.reportingTo?.takeIf { it.isNotBlank() }
                    ?: return@launch
                // Already filled at this level — chain still continues
                // upward FROM the existing pick (so manual overrides
                // propagate too).
                val existing = svStaffAtLevel(nextLevel)
                val resolved = existing ?: resolveSvStaff(reportingToId) ?: return@launch
                if (existing == null) {
                    assignSvStaffAtLevel(nextLevel, resolved)
                }
                current = resolved
                level = nextLevel
            }
        }
    }

    private fun svStaffAtLevel(level: SvHierarchyLevel): StaffData? = when (level) {
        SvHierarchyLevel.INCHARGE -> svIncharge
        SvHierarchyLevel.HOD -> svHod
        SvHierarchyLevel.AVP -> svAvp
        SvHierarchyLevel.GM -> svGm
        SvHierarchyLevel.SM -> svSm
    }

    private fun assignSvStaffAtLevel(level: SvHierarchyLevel, staff: StaffData) {
        val label = staff.name ?: "Selected"
        when (level) {
            SvHierarchyLevel.INCHARGE -> { svIncharge = staff; tvSvIncharge?.text = label }
            SvHierarchyLevel.HOD -> { svHod = staff; tvSvHod?.text = label }
            SvHierarchyLevel.AVP -> { svAvp = staff; tvSvAvp?.text = label }
            SvHierarchyLevel.GM -> { svGm = staff; tvSvGm?.text = label }
            SvHierarchyLevel.SM -> { svSm = staff; tvSvSm?.text = label }
        }
    }

    /**
     * Resolves a staff id to a StaffData object. Hits the in-memory
     * svStaffCache first (zero-RTT for sales/telesales rows the picker
     * already loaded), then falls back to /api/staff/get/{id} for
     * senior management rows that aren't in the cache. Returns null on
     * network error so the chain just stops cleanly.
     */
    private suspend fun resolveSvStaff(staffId: String): StaffData? {
        svStaffCache.firstOrNull { it.id == staffId }?.let { return it }
        return runCatching {
            val resp = api.getStaffDetail(session.bearerToken, staffId)
            // StaffFullData → StaffData. The reporting chain is the
            // only field we need beyond identity; everything else gets
            // best-effort filled from the detail response. We populate
            // BOTH reportingTo and reportingToId from the detail's
            // single `reportingTo` field (it's the staff id at this
            // layer — see SessionManager.bootstrap saving
            // `staff.reportingTo` into `session.reportingToId`).
            resp.staff?.let { full ->
                StaffData(
                    id = full.id,
                    name = full.name,
                    phone = full.phone,
                    role = full.role,
                    designation = full.designation,
                    status = full.status,
                    employeeId = full.employeeId,
                    department = full.department,
                    reportingTo = full.reportingTo,
                    reportingToId = full.reportingTo,
                )
            }
        }.getOrNull()
    }

    private fun showSvStaffPicker(
        title: String,
        items: List<StaffData>,
        onPicked: (StaffData) -> Unit,
    ) {
        SearchableSelectionDialog.show(
            context = requireContext(),
            title = title,
            options = items.map { staff ->
                SearchableOption(
                    item = staff,
                    title = staff.name ?: "Unnamed staff",
                    subtitle = listOfNotNull(staff.designation, staff.department, staff.employeeId)
                        .joinToString(" • ").takeIf { it.isNotBlank() },
                    keywords = listOfNotNull(staff.phone, staff.role, staff.status).joinToString(" "),
                )
            },
            emptyMessage = "No staff found",
        ) { onPicked(it) }
    }

    /**
     * Inflates one visitor card per expected attendee (capped at 12).
     *
     * Pre-fill behaviour:
     *   - Index 0 (first card): name + relation = "Self" use the cached
     *     lead/client name when available — the common 1-visitor case
     *     is the client themself, so save the user a tap.
     *   - All cards: when the telecaller pre-set attendees on the CP
     *     visit's SV-fix payload, replay those onto the cards in order
     *     (overrides the lead-only default on index 0).
     *
     * Field staff can edit anything pre-filled — this only sets the
     * initial values.
     */
    private fun renderVisitorRows(count: Int) {
        val rows = siteVisitorRows ?: return
        rows.removeAllViews()
        val safeCount = count.coerceIn(0, 12)
        val prefilled = cachedPrefilledAttendees ?: emptyList()
        val leadName = cachedLeadDisplayName
        repeat(safeCount) { index ->
            val card = layoutInflater.inflate(
                R.layout.item_outcome_site_visitor, rows, false
            )
            wireVisitorCardToggles(card)
            val attendee = prefilled.getOrNull(index)
            val nameField = card.findViewWithTag<EditText>("name")
            val relationField = card.findViewWithTag<TextView>("relation")
            val ageField = card.findViewWithTag<EditText>("age")
            when {
                attendee != null -> {
                    nameField?.setText(attendee.name.orEmpty())
                    relationField?.text = attendee.relation.orEmpty()
                    ageField?.setText(attendee.age.orEmpty())
                    if (attendee.isVeg == false) {
                        // Default layout pre-selects Veg; flip to Non-Veg
                        // when the telecaller captured otherwise.
                        card.findViewWithTag<TextView>("foodNonVeg")?.performClick()
                    }
                }
                index == 0 && !leadName.isNullOrBlank() -> {
                    nameField?.setText(leadName)
                    relationField?.text = "Self"
                }
            }
            rows.addView(card)
        }
    }

    private fun wireVisitorCardToggles(card: View) {
        val veg = card.findViewWithTag<TextView>("foodVeg")
        val nonVeg = card.findViewWithTag<TextView>("foodNonVeg")
        // Initial state: Veg pre-selected via the item layout. Wire the
        // toggle so the user can flip between Veg / Non-Veg.
        veg?.setOnClickListener {
            veg.setBackgroundResource(R.drawable.bg_outcome_segment_active)
            veg.setTextColor(Color.WHITE)
            nonVeg?.setBackgroundResource(R.drawable.bg_outcome_segment_inactive)
            nonVeg?.setTextColor(Color.parseColor("#475467"))
        }
        nonVeg?.setOnClickListener {
            nonVeg.setBackgroundResource(R.drawable.bg_outcome_segment_active)
            nonVeg.setTextColor(Color.WHITE)
            veg?.setBackgroundResource(R.drawable.bg_outcome_segment_inactive)
            veg?.setTextColor(Color.parseColor("#475467"))
        }
        // Relation dropdown opens a simple picker. "Self" sits at the
        // top because it's the most-used value — the first visitor row
        // is auto-filled with the lead's name + Self, and we want the
        // option present in the picker too so the user can re-select
        // it on subsequent cards or after editing.
        card.findViewWithTag<View>("relationRow")?.setOnClickListener {
            picker(
                "Relation",
                listOf(
                    "Self",
                    "Spouse",
                    "Parent",
                    "Sibling",
                    "Child",
                    "Friend",
                    "Colleague",
                    "Other",
                ),
            ) { card.findViewWithTag<TextView>("relation")?.text = it }
        }
    }

    private fun collectVisitors(): List<SiteVisitAttendeeRequest> {
        val rows = siteVisitorRows ?: return emptyList()
        val out = mutableListOf<SiteVisitAttendeeRequest>()
        for (i in 0 until rows.childCount) {
            val card = rows.getChildAt(i)
            val name = card.findViewWithTag<EditText>("name")?.text?.toString()?.trim().orEmpty()
            val relation = card.findViewWithTag<TextView>("relation")?.text?.toString()?.trim().orEmpty()
            val age = card.findViewWithTag<EditText>("age")?.text?.toString()?.trim().orEmpty()
            val vegBtn = card.findViewWithTag<TextView>("foodVeg")
            // Veg is "active" iff its background is the gradient drawable —
            // mirror that to isVeg=true on the API payload.
            val isVeg = (vegBtn?.currentTextColor == Color.WHITE)
            out.add(
                SiteVisitAttendeeRequest(
                    name = name.takeIf { it.isNotEmpty() },
                    relation = relation.takeIf { it.isNotEmpty() },
                    age = age.takeIf { it.isNotEmpty() },
                    isVeg = isVeg,
                )
            )
        }
        return out
    }

    /** Cab pickup time as "HH:mm", or null. */
    private fun svPickupTimeForStorage(): String? =
        tvSvPickupTime?.text?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(EditableTimeFormat::toStorage)

    /**
     * Same rules as the server (convex/lib/siteVisitDetails.ts): a named
     * visitor, a travel mode, and for a company cab the pickup time no later
     * than the visit time. Null when complete.
     */
    private fun svDetailError(visitTime: String?, visitors: List<SiteVisitAttendeeRequest>): String? {
        if (visitors.none { !it.name.isNullOrBlank() }) {
            return "Add at least one visitor (name) before fixing this Site Visit"
        }
        val mode = svTravelMode
        if (mode != "own_vehicle" && mode != "cab") {
            return "Choose Own Vehicle or Cab Vehicle under Pickup From"
        }
        if (mode == "cab") {
            val pickup = svPickupTimeForStorage() ?: return "Enter the cab pickup time"
            fun minutes(v: String?) = v?.split(":")?.takeIf { it.size >= 2 }
                ?.let { (it[0].toIntOrNull() ?: return@let null) * 60 + (it[1].take(2).toIntOrNull() ?: return@let null) }
            val p = minutes(pickup)
            val t = minutes(visitTime)
            if (p != null && t != null && p > t) return "Cab pickup time must be before the visit time"
        }
        return null
    }

    private fun persistSiteVisit() {
        val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID)
            ?: return showError("Missing CP visit id")
        val project = svProject ?: return showError("Please select a project")
        val date = tvSvDate?.text?.toString()?.trim().orEmpty()
        if (date.isEmpty()) return showError("Please pick a date")
        val time = tvSvTime?.text?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(EditableTimeFormat::toStorage)

        // BDO and Site Incharge are mandatory before an SV can be fixed from a
        // CP — the QR-scan counselling flow and the SV outcome authorisation
        // both key off them, so a missing/wrong assignment is exactly what
        // caused the earlier "wrong incharge" confusion. Site Incharge comes
        // from the picker (defaulting to the CP-assigned staff); BDO is the
        // staffer fixing the SV (session.staffId → server derives BDO from it).
        val inchargeId = svIncharge?.id ?: cpAssignedStaff?.id
        if (inchargeId.isNullOrBlank()) {
            return showError("Assign a Site Incharge before fixing this Site Visit")
        }
        if (session.staffId.isNullOrBlank()) {
            return showError("Assign a BDO before fixing this Site Visit")
        }
        // Attendees are now mandatory — require at least one NAMED visitor so SVs
        // stop being fixed with an empty attendee list (parity with the web
        // CP→SV convert). collectVisitors() emits a row per card incl. blank ones,
        // so check for a real name rather than a non-empty list.
        val svVisitors = collectVisitors()
        svDetailError(time, svVisitors)?.let { return showError(it) }
        // The SV inherits the CP's client identity — block the conversion when
        // there's no client name (it renders as "—" everywhere). The backend
        // enforces this too; this is the immediate, in-form feedback.
        val svClientName = cachedLeadDisplayName?.trim().orEmpty()
            .ifEmpty { cpClientName?.trim().orEmpty() }
        if (svClientName.isEmpty()) {
            return showError("This client has no name. Add the client's name before fixing a Site Visit.")
        }
        if (requestReferralBeforeNewClientCompletion(::persistSiteVisit)) return

        btnSubmit?.let { ButtonLoader.start(it, "Saving") }

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                recordPendingReferral(cpVisitId)
                // KOS-52: SV branch implies the user met the client at the
                // place, so we still flip clientMet=true on the CP visit.
                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    MarkClientMetRequest(id = cpVisitId, clientMet = true),
                )
                if (!metResp.success) {
                    finishCtaSiteVisit(metResp.error ?: "Failed to record client met")
                    return@launch
                }

                val convertResp = geoApi.convertCpVisitToSiteVisit(
                    session.bearerToken,
                    ConvertCpVisitToSiteVisitRequest(
                        id = cpVisitId,
                        projectId = project.id,
                        scheduledDate = date,
                        scheduledTime = time,
                        // Stamp the current user as BOTH the
                        // convertedBy slot and the telecaller. Without
                        // these the server falls back to the CP visit's
                        // assignedStaffId (which is often a different
                        // field staff) — and then the freshly-created
                        // SV never shows up in this user's mobile feed
                        // because `listForViewerAsMobileVisits` keys
                        // off telecallerId / convertedByStaffId /
                        // inchargeStaffId.
                        telecallerId = session.staffId,
                        convertedByStaffId = session.staffId,
                        // Gated above to be non-null (picker value, else the
                        // CP-assigned staff) so the SV always has a real Site
                        // Incharge — never the server's telecaller fallback.
                        inchargeStaffId = inchargeId,
                        hodStaffId = svHod?.id,
                        avpStaffId = svAvp?.id,
                        gmStaffId = svGm?.id,
                        seniorManagerStaffId = svSm?.id,
                        expectedAttendeeCount = etSvVisitorCount?.text?.toString()?.toIntOrNull()
                            ?.takeIf { it > 0 },
                        attendees = svVisitors.takeIf { it.isNotEmpty() },
                        pickupAddress = etSvPickupAddress?.text?.toString()?.trim()
                            ?.takeIf { it.isNotEmpty() },
                        pickupLat = svPickupLat,
                        pickupLng = svPickupLng,
                        pickupGoogleMapsLink = svPickupMapsLink,
                        pickupTime = if (svTravelMode == "cab") svPickupTimeForStorage() else null,
                        travelMode = svTravelMode,
                        notes = "Created from mobile CP visit",
                    ),
                )
                if (!convertResp.success) {
                    finishCtaSiteVisit(convertResp.error ?: "Failed to create site visit")
                    return@launch
                }
                val siteVisitId = convertResp.siteVisitId
                if (siteVisitId.isNullOrBlank()) {
                    finishCtaSiteVisit("Site visit was created without a confirmation ID. Refresh the CP before retrying.")
                    return@launch
                }
                geoApi.confirmCpConversion(
                    token = session.bearerToken,
                    cpVisitId = cpVisitId,
                    expectedOutcome = OUTCOME_SITE_VISIT,
                    expectedLinkedId = siteVisitId,
                    siteVisit = true,
                )?.let { error ->
                    finishCtaSiteVisit(error)
                    return@launch
                }

                setFragmentResult(
                    RESULT_KEY,
                    bundleOf(
                        KEY_CLIENT_MET to true,
                        KEY_OUTCOME to OUTCOME_SITE_VISIT,
                        KEY_OUTCOME_NOTES to "Converted to site visit",
                    ),
                )
                dismissAllowingStateLoss()
            } catch (e: Exception) {
                // Retrofit throws HttpException on a 5xx before deserialising
                // the response body — `e.message` is just "HTTP 500 Internal
                // Server Error" which is useless to the user. Try to extract
                // the JSON {error: "..."} the backend puts in the body so the
                // toast shows the actual reason (staff busy, project missing,
                // etc.) instead of a generic 500.
                val serverMessage = extractHttpErrorMessage(e)
                val message = serverMessage ?: e.message ?: "Network error"
                finishCtaSiteVisit(message)
                toastSafe(message, Toast.LENGTH_LONG)
            }
        }
    }

    /**
     * Pull the `{ error: "..." }` field out of a Retrofit HttpException's
     * error body. Returns null on any failure (non-HttpException, body
     * unreadable, JSON parse error, missing field). Mirrors the helper
     * AttendanceFlowViewModel uses for the same purpose.
     */
    private fun extractHttpErrorMessage(e: Throwable): String? {
        val httpEx = e as? retrofit2.HttpException ?: return null
        val raw = runCatching { httpEx.response()?.errorBody()?.string() }.getOrNull()
            ?: return null
        return runCatching {
            val obj = com.google.gson.JsonParser.parseString(raw).asJsonObject
            (obj.get("error")?.asString ?: obj.get("message")?.asString)
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun finishCtaSiteVisit(error: String) {
        btnSubmit?.let(ButtonLoader::stop)
        btnSubmit?.text = "Save"
        showError(error)
    }

    // ---- Postpone -------------------------------------------------------
    private fun persistPostpone() {
        val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID)
        if (!isSiteVisitMode && cpVisitId.isNullOrBlank()) {
            return showError("Missing CP visit id")
        }
        // Postpone captures a next-visit date + a reason. Both are
        // required: the date so the office knows when to re-run the
        // visit, the reason because the backend's setOutcome rejects an
        // empty postponeReasons array for outcome="postponed" (the reason
        // ships as that single entry, via postponedReasonsFromForm()).
        val nextDate = tvPostNextDate?.text?.toString()?.trim().orEmpty()
        if (nextDate.isBlank() || nextDate.equals("dd/mm/yyyy", ignoreCase = true)) {
            showError("Pick the next visit date")
            return
        }
        val reason = etPostNotes?.text?.toString()?.trim().orEmpty()
        if (isSiteVisitMode && svFollowUpForm?.isVisible == true) {
            // Booking Follow Up: the ticked reasons are required; notes optional.
            SvFollowUpRules.validate(svFollowUpForm!!.draft())?.let {
                showError(it)
                return
            }
        } else if (reason.isBlank()) {
            showError(
                if (isSiteVisitMode) "Enter a reason for follow up"
                else "Enter a reason for follow-up",
            )
            return
        }
        if (isSiteVisitMode) {
            // SV Follow up is an OUTCOME, not a reschedule: it completes the
            // visit and schedules a follow-up call for the assigned telecaller
            // to discuss the client's decision. It must NOT postpone (which
            // recreates an unassigned SV). The outcome buttons only unlock from
            // on_counselling, which setOutcome(follow_up) accepts.
            persistSvFollowUp(nextDate, reason)
            return
        }
        if (requestReferralBeforeNewClientCompletion(::persistPostpone)) return
        // The next-visit date rides in the human-readable notes blob (the
        // outcome request has no dedicated date field); the reason travels
        // separately via postponeReasons.
        finalizeTerminalOutcome(
            cpVisitId = cpVisitId.orEmpty(),
            outcomeEnum = OUTCOME_POSTPONED,
            notes = "Next visit: $nextDate — $reason",
            // "Follow up"/postpone on any CP spawns the next CP of the SAME
            // type on this date (booking_cp, collection_cp, …), server-side.
            followUpDate = displayDateToApiDate(nextDate),
        )
    }

    /**
     * SV follow-up: record outcome=follow_up on the visit. The backend completes
     * the SV and creates a follow-up call for the assigned telecaller/LMO on the
     * chosen date (followupDueDate) — it does NOT reschedule/recreate the SV.
     */
    private fun persistSvFollowUp(displayDate: String, reason: String) {
        val svId = argSiteVisitId?.takeIf { it.isNotBlank() } ?: run {
            showError("Missing site visit id")
            return
        }
        val apiDate = displayDateToApiDate(displayDate) ?: run {
            showError("Pick a valid next visit date")
            return
        }
        val followUpDraft = svFollowUpForm?.takeIf { it.isVisible }?.draft()
        btnSubmit?.let { ButtonLoader.start(it, "Saving") }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // No markOnCounselling here: counselling starts ONLY from the
                // client's QR scan. Advancing on_site -> on_counselling from the
                // outcome form let a DSV reach On Counselling without any scan.
                // setOutcome rejects on_site, and that is surfaced below.
                val resp = geoApi.setSiteVisitOutcomeConfirmed(
                    session.bearerToken,
                    SetSiteVisitOutcomeRequest(
                        id = svId,
                        outcome = OUTCOME_FOLLOW_UP,
                        followupDueDate = apiDate,
                        notes = reason.ifBlank { null },
                        followUpReasons = followUpDraft?.reasons,
                        followUpDetails = followUpDraft?.let { SvFollowUpRules.details(it) },
                    ),
                )
                if (!resp.success) {
                    finishCtaSave(resp.error ?: "Failed to save follow up")
                    return@launch
                }
                setFragmentResult(
                    RESULT_KEY,
                    bundleOf(KEY_CLIENT_MET to true, KEY_OUTCOME to OUTCOME_FOLLOW_UP),
                )
                dismissAllowingStateLoss()
            } catch (e: Exception) {
                // Surface the backend's real {error:"..."} (a permission denial
                // or a downstream failure) instead of a bare "HTTP 500".
                val serverMessage = extractHttpErrorMessage(e)
                finishCtaSave(serverMessage ?: e.message ?: "Network error")
            }
        }
    }

    /** Picker display "dd/MM/yyyy" -> API "yyyy-MM-dd"; null if unparseable. */
    private fun displayDateToApiDate(display: String): String? = runCatching {
        val parsed = SimpleDateFormat("dd/MM/yyyy", Locale.US).parse(display)
            ?: return null
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(parsed)
    }.getOrNull()

    // ---- Not Interested -------------------------------------------------
    private fun persistNotInterested() {
        val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID)
        if (!isSiteVisitMode && cpVisitId.isNullOrBlank()) {
            return showError("Missing CP visit id")
        }
        // Same web validation: at least one reason must be ticked.
        val picks = niPicksFromForm()
        if (picks.isEmpty()) {
            showError("Select at least one reason")
            return
        }
        val notes = etNiNotes?.text?.toString()?.trim().orEmpty().takeIf { it.isNotBlank() }
        // For the CP path the backend's setOutcome doesn't accept
        // notInterestedReasons / notInterestedDetails — only `notes`.
        // We serialize the structured picks into the notes blob so the
        // web admin opening the row still sees what the operator
        // selected and any per-reason detail they typed. The SV path
        // ships them as structured fields (handled in
        // finalizeTerminalOutcome).
        val serializedForCp = buildNotInterestedNotesForCp(picks, notes)
        if (requestReferralBeforeNewClientCompletion(::persistNotInterested)) return
        finalizeTerminalOutcome(
            cpVisitId = cpVisitId.orEmpty(),
            outcomeEnum = OUTCOME_NOT_INTERESTED,
            notes = serializedForCp,
        )
    }

    private data class NotInterestedPick(val reason: String, val detail: String?)

    /**
     * Walks the (checkbox, detail-input) pairs in display order and
     * returns one entry per ticked reason. Detail is null when the
     * inline input is empty — matches the web's
     * `notInterestedDetails.map(r => ({ reason, detail: trim() || undefined }))`
     * shape so the rows that land in the DB are isomorphic.
     */
    private fun niPicksFromForm(): List<NotInterestedPick> {
        val pairs = niReasonPairs()
        val picks = mutableListOf<NotInterestedPick>()
        pairs.forEachIndexed { index, (cb, detailInput) ->
            if (cb?.isChecked == true) {
                val detail = detailInput?.text?.toString()?.trim().orEmpty()
                picks += NotInterestedPick(
                    reason = NI_REASON_LABELS[index],
                    detail = detail.takeIf { it.isNotBlank() },
                )
            }
        }
        return picks
    }

    /**
     * Mobile-only serializer: turns the structured picks into a
     * human-readable notes blob for CP visits, since the CP backend
     * doesn't have notInterestedReasons / notInterestedDetails
     * columns. Keeps general notes after a blank line so the web
     * admin can distinguish "what was selected" from "what was
     * typed". Returns just the general notes when picks is empty
     * (never expected — persistNotInterested gates on picks first).
     */
    private fun buildNotInterestedNotesForCp(
        picks: List<NotInterestedPick>,
        generalNotes: String?,
    ): String = buildString {
        if (picks.isNotEmpty()) {
            append("Reasons: ")
            append(picks.joinToString(", ") { it.reason })
            picks.filter { !it.detail.isNullOrBlank() }.forEach {
                append("\n• ").append(it.reason).append(": ").append(it.detail)
            }
        }
        if (!generalNotes.isNullOrBlank()) {
            if (isNotEmpty()) append("\n\n")
            append(generalNotes)
        }
    }.trim()

    /**
     * Shared persistence path for the terminal outcomes (Postpone /
     * Not Interested): mark the client as met (since the user reached
     * this sheet only after the OTP-verified "Yes, I saw the client"
     * branch) and then set the outcome with a serialized notes payload.
     */
    private fun finalizeTerminalOutcome(
        cpVisitId: String,
        outcomeEnum: String,
        notes: String,
        // Postpone's next-visit date (yyyy-MM-dd). For a Booking CP the backend
        // spawns another booking_cp for this date; ignored for other cpTypes.
        followUpDate: String? = null,
    ) {
        btnSubmit?.let { ButtonLoader.start(it, "Saving") }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // SV mode: write directly to the siteVisits row via the
                // dedicated endpoint. No markClientMet (there's no CP
                // visit to mark), no CP setOutcome. The SV path accepts
                // the same outcome strings (postponed / not_interested)
                // and stores notes/reasons on the row.
                if (isSiteVisitMode) {
                    val svId = argSiteVisitId
                        ?: run {
                            finishCtaSave("Missing site visit id")
                            return@launch
                        }
                    // setOutcome only accepts on_counselling / picked_from_site /
                    // dropped. Do NOT advance on_site -> on_counselling here:
                    // that silently skipped the client QR scan (a DSV opened On
                    // Counselling with no scan, and a failed save left it there
                    // with the outcome enabled on the web). Counselling starts
                    // only from the QR scan; the rejection is explained below.
                    val resp = geoApi.setSiteVisitOutcomeConfirmed(
                        session.bearerToken,
                        SetSiteVisitOutcomeRequest(
                            id = svId,
                            outcome = outcomeEnum,
                            postponeReasons = if (outcomeEnum == OUTCOME_POSTPONED)
                                postponedReasonsFromForm() else null,
                            notInterestedReasons = if (outcomeEnum == OUTCOME_NOT_INTERESTED)
                                notInterestedReasonsFromForm() else null,
                            // SV backend's setOutcome stores notInterestedDetails
                            // alongside notInterestedReasons — same shape the
                            // web SV detail page reads from. Per-reason detail
                            // strings come from the inline inputs that
                            // appear under each checked reason.
                            notInterestedDetails = if (outcomeEnum == OUTCOME_NOT_INTERESTED)
                                notInterestedDetailsFromForm() else null,
                            notes = notes,
                        ),
                    )
                    if (!resp.success) {
                        finishCtaSave(resp.error ?: "Failed to save outcome")
                        return@launch
                    }
                    setFragmentResult(
                        RESULT_KEY,
                        bundleOf(KEY_CLIENT_MET to true, KEY_OUTCOME to outcomeEnum),
                    )
                    dismissAllowingStateLoss()
                    return@launch
                }

                recordPendingReferral(cpVisitId)
                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    MarkClientMetRequest(id = cpVisitId, clientMet = true),
                )
                if (!metResp.success) {
                    finishCtaSave(metResp.error ?: "Failed to record client met")
                    return@launch
                }
                val outcomeResp = geoApi.setCpVisitOutcomeConfirmed(
                    session.bearerToken,
                    SetOutcomeRequest(
                        id = cpVisitId,
                        outcome = outcomeEnum,
                        // Backend's setOutcome throws when outcome="postponed"
                        // and postponeReasons is empty/null. We now drive the
                        // CP path off the same checkbox set the SV path uses,
                        // so the row that lands in `clientPlaceVisits` looks
                        // identical no matter which surface saved it.
                        postponeReasons = if (outcomeEnum == OUTCOME_POSTPONED)
                            postponedReasonsFromForm() else null,
                        notes = notes,
                        followUpDate = followUpDate,
                    ),
                    actingStaffId = session.staffId,
                    jointCp = isJointCp,
                )
                if (!outcomeResp.success) {
                    finishCtaSave(outcomeResp.error ?: "Failed to save outcome")
                    return@launch
                }
                val result = bundleOf(
                    KEY_CLIENT_MET to true,
                    KEY_OUTCOME to outcomeEnum,
                    KEY_OUTCOME_NOTES to notes,
                )
                if (outcomeEnum == OUTCOME_POSTPONED) {
                    result.putStringArrayList(KEY_POSTPONE_REASONS, ArrayList(postponedReasonsFromForm()))
                    result.putString(KEY_FOLLOW_UP_DATE, followUpDate)
                }
                outcomeResp.revisit?.let { revisit ->
                    result.putString(KEY_REVISIT_STATUS, revisit.creationStatus)
                    result.putString(KEY_REVISIT_REASON, revisit.reason)
                    result.putString(KEY_REVISIT_DATE, revisit.scheduledDate)
                    result.putString(KEY_REVISIT_TIME, revisit.scheduledTime)
                    result.putString(KEY_REVISIT_VISIT_ID, revisit.visitId)
                    result.putString(KEY_REVISIT_ERROR, revisit.error)
                }
                setFragmentResult(RESULT_KEY, result)
                dismissAllowingStateLoss()
            } catch (e: Exception) {
                // Retrofit throws HttpException on a 5xx before deserialising the
                // body, so `e.message` is just "HTTP 500" — useless to the
                // operator. Pull the backend's real {error:"..."} out of the body
                // (e.g. an invalid-status transition or a validator rejection) so
                // the sheet shows the actual reason. Mirrors persistSiteVisit's catch.
                val serverMessage = extractHttpErrorMessage(e)
                val message = serverMessage ?: e.message ?: "Network error"
                val wasOtherOutcome = otherOutcomeSaving
                finishCtaSave(message)
                if (!wasOtherOutcome) {
                    toastSafe(message, Toast.LENGTH_LONG)
                }
            }
        }
    }

    /**
     * Best-effort extraction of structured postpone reasons from the
     * Postpone tab's form. The current CP path doesn't actually pass
     * these to the server (sends notes only), so for SV mode we
     * synthesise a single-element array from the captured fields when
     * present. The SV backend requires a non-empty array for
     * outcome=postponed.
     */
    /**
     * Pulls the currently-checked postpone reason labels in the SAME
     * order and SAME wording as the web's POSTPONE_REASONS list — so
     * the row that lands in `clientPlaceVisits.postponeReasons` is
     * byte-identical whether the operator saved from web or mobile.
     * No fallback synthesis: an empty result is a real signal that
     * the operator hit Save without ticking anything, and the caller
     * (persistPostpone) shows the same gist error the web shows.
     */
    private fun postponedReasonsFromForm(): List<String> {
        // The postpone form now carries a single free-text reason rather
        // than a checklist; ship it as the one-element array the backend
        // requires. Empty → caller (persistPostpone) shows the gist error.
        val reason = etPostNotes?.text?.toString()?.trim().orEmpty()
        return if (reason.isBlank()) emptyList() else listOf(reason)
    }

    /**
     * SV-path version of the picker — returns just the checked reason
     * labels (no details). Web-canonical strings; same order as
     * NOT_INTERESTED_REASONS. The SV backend's setOutcome rejects an
     * empty array when outcome="not_interested" so the caller gates
     * on picks first in persistNotInterested.
     */
    private fun notInterestedReasonsFromForm(): List<String> =
        niPicksFromForm().map { it.reason }

    /**
     * Companion to notInterestedReasonsFromForm — returns the
     * { reason, detail } pairs for the SV mutation. The backend stores
     * this on siteVisits.notInterestedDetails so the web admin's
     * detail-display reads identically.
     */
    private fun notInterestedDetailsFromForm(): List<SvNotInterestedDetail> =
        niPicksFromForm().map { SvNotInterestedDetail(reason = it.reason, detail = it.detail) }

    private fun finishCtaSave(rawError: String) {
        val error = com.manjugroups.m_connect.ui.marketing.siteVisitOutcomeUserMessage(rawError)
        btnSubmit?.let(ButtonLoader::stop)
        btnSubmit?.text = "Save"
        if (otherOutcomeSaving) {
            otherOutcomeSaving = false
            toastSafe(error, Toast.LENGTH_LONG)
            if (lockedFromProposedSv) {
                if (!outcomeChosen) {
                    maybeShowOutcomePicker()
                    return
                }
                btnCpLockedCancel?.let(ButtonLoader::stop)
                btnCpLockedCancel?.text = "Cancel SV"
                btnCpLockedReject?.isClickable = true
                btnCpLockedConfirm?.let(ButtonLoader::stop)
                btnCpLockedConfirm?.isClickable = true
                showError(error)
                return
            }
            // The parent completion sheet remains intentionally hidden while
            // the compact remarks prompt is shown. On failure, close only the
            // UI flow so it cannot leave an invisible modal over the screen;
            // the visit itself remains open because no success result is sent.
            dismissAllowingStateLoss()
            return
        }
        showError(error)
    }

    /**
     * Parse the Booking-tab date row into yyyy-MM-dd for the API.
     * The picker writes "dd/MM/yyyy"; we just rewrite. Returns null
     * when the field is empty or holds the placeholder so callers
     * can fall back to today.
     */
    // ── Client Image (web parity: optional client photo) ──

    private fun openClientImageCamera() {
        val ctx = context ?: return
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.CAMERA
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            showClientImageCamera()
        } else {
            clientImageCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun showClientImageCamera() {
        // Plain local, NOT .apply{} — inside apply the camera sheet becomes
        // the implicit receiver and unqualified view/context resolve to IT
        // (the documented crash pitfall from the daily-log form).
        val camera = com.manjugroups.m_connect.ui.chat.CustomCameraBottomSheet()
        camera.setListener(object :
            com.manjugroups.m_connect.ui.chat.CustomCameraBottomSheet.CameraResultListener {
            override fun onMediaCaptured(uri: Uri, isVideo: Boolean) {
                if (!isVideo) uploadClientImage(uri)
            }

            override fun onGalleryClicked() {
                pickClientImage.launch(
                    PickVisualMediaRequest(
                        ActivityResultContracts.PickVisualMedia.ImageOnly
                    )
                )
            }
        })
        camera.showOnce(childFragmentManager, "client_image_camera")
    }

    private fun uploadClientImage(uri: Uri) {
        val ctx = context ?: return
        tvClientImageAction?.text = "Uploading…"
        cardClientImageUpload?.isEnabled = false
        btnClientImageAction?.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            // Off the main thread: copying a multi-MB camera photo through
            // the ContentResolver on Main is an ANR risk.
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val cr = ctx.contentResolver
                    val mime = cr.getType(uri) ?: "image/jpeg"
                    val ext = when {
                        mime.contains("png") -> "png"
                        mime.contains("webp") -> "webp"
                        else -> "jpg"
                    }
                    val tmp = java.io.File.createTempFile("client_", ".$ext", ctx.cacheDir)
                    cr.openInputStream(uri).use { input ->
                        tmp.outputStream().use { output -> input?.copyTo(output) }
                    }
                    val uploaded = StorageUploader.upload(
                        api, session.bearerToken, tmp, contentType = mime,
                        purpose = com.manjugroups.m_connect.network.MobileStoragePurpose.MOBILE_GENERIC,
                    )
                    tmp.delete()
                    uploaded
                }
            }.getOrNull()
            if (!isAdded) return@launch
            cardClientImageUpload?.isEnabled = true
            btnClientImageAction?.isEnabled = true
            val storageId = result?.storageId
            if (storageId.isNullOrBlank()) {
                Toast.makeText(
                    requireContext(),
                    result?.errorMessage ?: "Couldn't upload the client image",
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                clientImageStorageId = storageId
                clientImageFileName = "client-photo.jpg"
                clientImageLocalUri = uri
            }
            renderClientImage()
        }
    }

    private fun renderClientImage() {
        val hasImage = !clientImageStorageId.isNullOrBlank()
        tvClientImageAction?.text = if (hasImage) "Change Client Pic" else "Upload Client Pic"
        rowClientImagePreview?.visibility = if (hasImage) View.VISIBLE else View.GONE
        tvClientImageName?.text = clientImageFileName ?: "Client image uploaded"
        val img = imgClientPhoto ?: return
        img.clipToOutline = true
        val local = clientImageLocalUri
        if (hasImage && local != null) {
            img.load(local)
        } else if (hasImage && !clientImageStorageId.isNullOrBlank()) {
            val url = com.manjugroups.m_connect.network.MobileStorageFiles.resolve(clientImageStorageId)
            img.load(url) {
                placeholder(R.drawable.ic_outcome_person)
                error(R.drawable.ic_outcome_person)
            }
        } else {
            img.load(R.drawable.ic_outcome_person)
        }
    }

    private fun chooseBookingDocument(kind: BookingDocumentKind) {
        pendingBookingDocumentKind = kind
        pickBookingDocument.launch(arrayOf("application/pdf", "image/*"))
    }

    private fun uploadBookingDocument(uri: Uri, kind: BookingDocumentKind) {
        val ctx = context ?: return
        val target = when (kind) {
            BookingDocumentKind.ADVANCE_PROOF -> btnPayProofUpload
            BookingDocumentKind.AADHAAR -> btnStaffAadhaarUpload
            BookingDocumentKind.AADHAAR_BACK -> btnStaffAadhaarBackUpload
            BookingDocumentKind.PAN -> btnStaffPanUpload
            BookingDocumentKind.CEF_FRONT -> btnStaffCefFrontUpload
            BookingDocumentKind.CEF_BACK -> btnStaffCefBackUpload
        }
        target?.setUploading(true)
        viewLifecycleOwner.lifecycleScope.launch {
            val displayName = resolveDocumentName(uri)
            val mime = ctx.contentResolver.getType(uri) ?: "application/octet-stream"
            val uploaded = runCatching {
                withContext(Dispatchers.IO) {
                    val suffix = displayName.substringAfterLast('.', "bin").take(8)
                    val temp = java.io.File.createTempFile("booking_doc_", ".$suffix", ctx.cacheDir)
                    try {
                        ctx.contentResolver.openInputStream(uri).use { input ->
                            requireNotNull(input) { "Unable to read selected file" }
                            temp.outputStream().use { output -> input.copyTo(output) }
                        }
                        StorageUploader.upload(
                            api,
                            session.bearerToken,
                            temp,
                            contentType = mime,
                            purpose = com.manjugroups.m_connect.network.MobileStoragePurpose.STAFF_DOCUMENT,
                        )
                    } finally {
                        temp.delete()
                    }
                }
            }.getOrNull()
            if (!isAdded) return@launch
            val storageId = uploaded?.storageId
            if (storageId.isNullOrBlank()) {
                target?.setUploadedFileName(null)
                Toast.makeText(
                    requireContext(),
                    uploaded?.errorMessage ?: "Couldn't upload the selected file",
                    Toast.LENGTH_SHORT,
                ).show()
                return@launch
            }
            when (kind) {
                BookingDocumentKind.ADVANCE_PROOF -> {
                    advanceProofStorageId = storageId
                    advanceProofFileName = displayName
                }
                BookingDocumentKind.AADHAAR -> {
                    aadhaarDocumentStorageId = storageId
                    aadhaarDocumentFileName = displayName
                }
                BookingDocumentKind.AADHAAR_BACK -> {
                    aadhaarBackDocumentStorageId = storageId
                    aadhaarBackDocumentFileName = displayName
                }
                BookingDocumentKind.PAN -> {
                    panDocumentStorageId = storageId
                    panDocumentFileName = displayName
                }
                BookingDocumentKind.CEF_FRONT -> {
                    cefFormFrontDocumentStorageId = storageId
                    cefFormFrontDocumentFileName = displayName
                }
                BookingDocumentKind.CEF_BACK -> {
                    cefFormBackDocumentStorageId = storageId
                    cefFormBackDocumentFileName = displayName
                }
            }
            target?.setUploadedFileName(displayName)
            scheduleDraftPushIfActive()
        }
    }

    private fun resolveDocumentName(uri: Uri): String {
        val cursor = context?.contentResolver?.query(uri, null, null, null, null)
        cursor?.use {
            val index = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && it.moveToFirst()) {
                it.getString(index)?.takeIf(String::isNotBlank)?.let { name -> return name }
            }
        }
        return "booking-document"
    }

    private fun bookingDateForApi(): String? {
        val raw = tvBookDate?.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals("dd/mm/yyyy", ignoreCase = true)) return null
        return dateTextForApi(raw)
    }

    // ── Payment plan (web parity: booking-new-page PAYMENT_PLAN_DAYS) ──

    /** Day window for the scheduled payment dates under [plan]. */
    private fun paymentPlanDays(plan: String = payPlan): Int = when (plan) {
        "Flexi" -> 60
        "Special" -> 180
        else -> 30
    }

    private fun allotmentDueDays(): Int =
        bookingProject?.allotmentDueDays?.toInt()?.takeIf { it > 0 } ?: 10

    private fun scheduledPaymentMaxDays(): Int = if (payPlan == "Flexi") {
        maxOf(plotScheduleMaxDays, allotmentDueDays())
    } else {
        paymentPlanDays()
    }

    private fun planLabel(plan: String): String = "$plan (max ${paymentPlanDays(plan)} days)"

    private fun planFromLabel(label: String): String = label.substringBefore(" (").trim()

    private fun specialPaymentAllowed(): Boolean =
        bookingProject?.specialPaymentEnabled == true ||
            plotPrefillSpecialPayment ||
            projectDetailSpecialPayment

    /** The trimmed marketing-projects / plot-prefill responses only carry
     *  specialPaymentEnabled on newer backends — /api/projects/get returns
     *  the raw project doc on ANY deploy, so resolve the flag there whenever
     *  the trimmed sources leave it unknown. Retries, because a single
     *  silent failure on a flaky field network would permanently hide the
     *  Special plan for this sheet. */
    private fun resolveProjectSpecialPaymentFlag(projectId: String?) {
        if (projectId.isNullOrBlank()) return
        viewLifecycleOwner.lifecycleScope.launch {
            repeat(3) { attempt ->
                val resp = runCatching {
                    api.getProjectDetail(session.bearerToken, projectId)
                }.getOrNull()
                val enabled = resp?.project?.specialPaymentEnabled
                if (enabled != null) {
                    if (!isAdded) return@launch
                    // A late response for a project the user switched away
                    // from must not gate the currently selected one.
                    val current = bookingProject?.id
                    if (current != null && current != projectId) return@launch
                    projectDetailSpecialPayment = enabled
                    ensurePaymentPlanAllowed()
                    return@launch
                }
                if (attempt < 2) delay(1200L * (attempt + 1))
            }
        }
    }

    /** Regular and Flexi always; Special only for enabled projects. */
    private fun paymentPlanOptions(): List<String> = buildList {
        add(planLabel("Regular"))
        add(planLabel("Flexi"))
        if (specialPaymentAllowed()) add(planLabel("Special"))
    }

    /** Web parity: a project without the flag can't keep a Special plan. */
    private fun ensurePaymentPlanAllowed() {
        if (payPlan == "Special" && !specialPaymentAllowed()) {
            payPlan = "Regular"
            tvPayPlan?.text = planLabel(payPlan)
            clampPaymentDatesToPlan()
        }
    }

    /** bookingDate + [days] as a DatePicker max; null without a booking date. */
    private fun paymentDateLimitMillis(days: Int): Long? {
        if (days <= 0) return null
        val iso = bookingDateForApi() ?: return null
        val parsed = runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(iso)
        }.getOrNull() ?: return null
        return Calendar.getInstance().apply {
            time = parsed
            add(Calendar.DAY_OF_YEAR, days)
        }.timeInMillis
    }

    /** Days from the booking date to [raw]; null when either is unparsable. */
    private fun daysFromBooking(raw: CharSequence?): Int? {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val booking = bookingDateForApi()
            ?.let { runCatching { fmt.parse(it) }.getOrNull() } ?: return null
        val target = dateTextForApi(raw)
            ?.let { runCatching { fmt.parse(it) }.getOrNull() } ?: return null
        return ((target.time - booking.time) / 86_400_000L).toInt()
    }

    /** Snap any scheduled date beyond the current plan's window back to the
     *  window edge — same as the web's clamp on plan/booking-date changes. */
    private fun clampPaymentDatesToPlan() {
        val out = SimpleDateFormat("dd/MM/yyyy", Locale.US)
        fun clamp(tv: TextView?, maxDays: Int) {
            val days = daysFromBooking(tv?.text) ?: return
            if (days > maxDays) {
                paymentDateLimitMillis(maxDays)?.let {
                    tv?.text = out.format(java.util.Date(it))
                }
            }
        }
        clamp(tvPayAllotDate, allotmentDueDays())
        val cap = scheduledPaymentMaxDays()
        clamp(tvPay2Date, cap)
        clamp(tvPay3Date, cap)
        clamp(tvPay4Date, cap)
    }

    /** Save-time guard mirroring the web's validation messages. */
    private fun validatePaymentSchedule(): String? {
        daysFromBooking(tvPayAllotDate?.text)?.let { days ->
            if (days < 0) return "Allotment Due Date cannot be before booking date"
            if (days > allotmentDueDays()) {
                return "Allotment Due Date cannot exceed ${allotmentDueDays()} days from booking date"
            }
        }
        val cap = scheduledPaymentMaxDays()
        listOf("2nd" to tvPay2Date, "3rd" to tvPay3Date, "4th" to tvPay4Date)
            .forEach { (label, tv) ->
                daysFromBooking(tv?.text)?.let { days ->
                    if (days < 0) return "$label payment date cannot be before booking date"
                    if (cap > 0 && days > cap) {
                        return "$payPlan plan $label payment date cannot exceed $cap days"
                    }
                }
            }
        daysFromBooking(tvPayPrefReg?.text)?.let { days ->
            if (days < 0) return "Preferred registration date cannot be before booking date"
        }
        return null
    }

    private fun dateTextForApi(raw: CharSequence?): String? {
        val value = raw?.toString()?.trim().orEmpty()
        if (value.isBlank() || value.contains("dd/", ignoreCase = true)) return null
        val out = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        listOf("yyyy-MM-dd", "dd/MM/yyyy", "dd-MM-yyyy").forEach { pattern ->
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).parse(value)
            }.getOrNull()
            if (parsed != null) return out.format(parsed)
        }
        return null
    }

    private fun textOrNull(value: CharSequence?): String? =
        value?.toString()?.trim()?.takeIf {
            it.isNotBlank() &&
                !it.equals("select", ignoreCase = true) &&
                !it.startsWith("select ", ignoreCase = true) &&
                !it.equals("dd/mm/yyyy", ignoreCase = true)
        }

    private fun numberOrNull(value: CharSequence?): Double? =
        value?.toString()?.trim()?.replace(",", "")?.takeIf { it.isNotBlank() }?.toDoubleOrNull()

    private fun composeAddress(vararg parts: CharSequence?): String? =
        parts.mapNotNull(::textOrNull).joinToString(", ").takeIf { it.isNotBlank() }

    private fun buildBookingRequest(
        sourceType: String,
        cpVisitId: String? = null,
        siteVisitId: String? = null,
    ): CreateBookingRequest? {
        // Match web's /marketing/bookings/new — only 3 hard requirements:
        // Mobile Number, Client Name, Booking Date. Everything else is
        // optional and the row lands in `bookings` with whatever the
        // operator filled. Project / Plot / staff routing / charges are
        // all encouraged (the labels still hint placeholder text) but
        // not enforced — same as the web. Operators on the field can
        // capture a booking with partial info and the office completes
        // it later.
        val phone = textOrNull(etClientMobile?.text) ?: textOrNull(tvFormPhone?.text)
        val name = textOrNull(etFormName?.text)
        val project = bookingProject
        val unit = bookingUnit
        if (phone.isNullOrBlank()) {
            finishCta(error = "Mobile Number is required")
            return null
        }
        if (name.isNullOrBlank()) {
            finishCta(error = "Client Name is required")
            return null
        }
        if (bookingDateForApi() == null) {
            finishCta(error = "Booking Date is required")
            return null
        }
        // Web-parity payment-schedule windows from project and plan settings.
        validatePaymentSchedule()?.let { message ->
            finishCta(error = message)
            return null
        }
        val bookingCost = numberOrNull(etChargeBookingCost?.text)
        val advanceAmount = numberOrNull(etPayAdvanceAmount?.text)
        val bookingType = textOrNull(tvBookType?.text)
        val isExchange = bookingType == "EXCHANGE" || bookingType == "INTERNAL EXCHANGE"
        val specialConsideration = numberOrNull(etChargeSpecialConsideration?.text) ?: 0.0
        val agreedAmount = bookingCost?.minus(specialConsideration)
        val exchangeValue = numberOrNull(etBookExchangeValue?.text)
        val finance = bookingFinanceSnapshot()
        return CreateBookingRequest(
            clientName = name,
            mobileNumber = phone,
            clientImageStorageId = clientImageStorageId,
            clientImageFileName = if (clientImageStorageId != null) clientImageFileName else null,
            bookingDate = bookingDateForApi() ?: SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .format(Calendar.getInstance().time),
            // Booking follow-up CP is scheduled for the booking date by default;
            // the backend spawns a booking_cp for the same staff/client to
            // service it. (A dedicated date/time picker on the booking form is a
            // fast-follow.)
            bookingCpDate = bookingDateForApi(),
            leadId = prefilledLeadId,
            title = textOrNull(tvFormTitle?.text),
            fatherSpouseName = textOrNull(etFormFather?.text),
            dateOfBirth = dateTextForApi(tvFormDob?.text),
            anniversaryDate = dateTextForApi(tvFormAnniversary?.text),
            alternateNumbers = textOrNull(etFormAltNumber?.text),
            whatsappNumber = textOrNull(etFormWhatsApp?.text),
            email = textOrNull(etFormEmail?.text),
            pincode = textOrNull(etFormPincode?.text),
            homeAddress = composeAddress(
                etFormHomeDoorNo?.text,
                etFormHomeStreet?.text,
                etFormHomeAddress?.text,
                etFormHomeAddressLine2?.text,
            ),
            profession = textOrNull(tvProfProfession?.text),
            designation = textOrNull(etProfDesignation?.text),
            department = if (textOrNull(tvProfProfession?.text) == "Salaried") {
                if (textOrNull(tvProfDepartment?.text) == "Other") {
                    textOrNull(etProfOtherDepartment?.text)
                } else {
                    textOrNull(tvProfDepartment?.text)
                }
            } else null,
            incomePerAnnum = textOrNull(etProfIncome?.text),
            officeName = textOrNull(etOfficeName?.text),
            officeAddress = composeAddress(
                etOfficeDoorNo?.text,
                etOfficeStreet?.text,
                etOfficeAddress?.text,
                etOfficeAddressLine2?.text,
            ),
            officeArea = textOrNull(etOfficeArea?.text),
            officePincode = textOrNull(etOfficePincode?.text),
            state = textOrNull(etFormState?.text),
            district = textOrNull(etFormDistrict?.text),
            location = textOrNull(etFormLocation?.text),
            officeMobile = textOrNull(etOfficeMobile?.text),
            officePhone = textOrNull(etOfficePhone?.text),
            officeEmail = textOrNull(etOfficeEmail?.text),
            nationality = textOrNull(tvFormNationality?.text),
            projectId = project?.id,
            plotId = unit?.id,
            plotNo = unit?.unitNumber,
            bookingType = bookingType,
            conversionManualEntry = if (bookingType == "CONVERSION") bookConversionManualEntry else null,
            manualConversionProjectName = if (bookingType == "CONVERSION" && bookConversionManualEntry)
                textOrNull(etBookConversionProject?.text) else null,
            manualConversionPlotNo = if (bookingType == "CONVERSION" && bookConversionManualEntry)
                textOrNull(etBookConversionPlot?.text) else null,
            manualConversionCredit = if (bookingType == "CONVERSION" && bookConversionManualEntry)
                numberOrNull(etBookConversionCredit?.text) else null,
            conversionNotes = if (bookingType == "CONVERSION" && bookConversionManualEntry)
                textOrNull(etBookConversionNotes?.text) else null,
            sourceExchangeBookingId = when {
                bookingType == "CONVERSION" && !bookConversionManualEntry ->
                    textOrNull(etBookConversionSourceBooking?.text)
                isExchange && !bookExchangeManualEntry ->
                    textOrNull(etBookExchangeSourceBooking?.text)
                else -> null
            },
            exchangeManualEntry = if (isExchange) bookExchangeManualEntry else null,
            exchangeLookupProjectId = if (bookingType == "INTERNAL EXCHANGE" && !bookExchangeManualEntry)
                textOrNull(etBookExchangeLookupProject?.text) else null,
            exchangeLookupPlotNo = if (bookingType == "INTERNAL EXCHANGE" && !bookExchangeManualEntry)
                textOrNull(etBookExchangeLookupPlot?.text) else null,
            exchangeConnectedMobileNumber = if (bookingType == "INTERNAL EXCHANGE" && !bookExchangeManualEntry)
                textOrNull(etBookExchangeMobile?.text)?.filter(Char::isDigit) else null,
            manualExchangeProjectName = if (isExchange && bookExchangeManualEntry)
                textOrNull(etBookExchangeProject?.text) else null,
            manualExchangePlotNo = if (isExchange && bookExchangeManualEntry)
                textOrNull(etBookExchangePlot?.text) else null,
            manualExchangeExtentSqft = if (isExchange && bookExchangeManualEntry)
                numberOrNull(etBookExchangeExtent?.text) else null,
            exchangeOldRegisteredValue = if (isExchange) exchangeValue else null,
            exchangeNewValue = if (bookingType == "EXCHANGE") agreedAmount else null,
            exchangeBalancePayable = if (bookingType == "EXCHANGE") finance.exchangeBalance else null,
            exchangeNotes = if (isExchange) textOrNull(etBookExchangeNotes?.text) else null,
            cefNo = textOrNull(etBookCef?.text),
            isDuplicateBooking = bookDuplicate,
            isAgainstSV = bookIsAgainstVisit == YesNo.YES,
            svName = if (bookIsAgainstVisit == YesNo.YES) textOrNull(etBookSvName?.text) else null,
            svMobileNo = if (bookIsAgainstVisit == YesNo.YES) textOrNull(etBookSvMobile?.text) else null,
            propertyType = textOrNull(tvBookProperty?.text),
            bookingMode = textOrNull(tvBookMode?.text),
            clientSource = textOrNull(tvBookSource?.text),
            clientSourceName = textOrNull(etBookSourceName?.text),
            clientSourceMobile = textOrNull(etBookSourceMobile?.text),
            secondaryCampaign = if (isCampaignClientSource())
                textOrNull(etBookSecondaryCampaign?.text)?.uppercase(Locale.US) else null,
            referralBenefit = textOrNull(etBookReferralBenefit?.text),
            bookingCost = bookingCost,
            guidelineValue = numberOrNull(etChargeGuidelineValue?.text),
            specialConsideration = numberOrNull(etChargeSpecialConsideration?.text),
            specialConsiderationReason = textOrNull(etChargeScReason?.text),
            discountApprovedBy = bookingStaffDiscount?.id,
            specialConsiderationValidity = numberOrNull(etChargeScValidity?.text),
            promotionalOffers = textOrNull(etChargePromoOffers?.text),
            promotionalOffersTnC = textOrNull(tvChargePromoTnc?.text),
            promotionalOfferValue = numberOrNull(etChargePromoValue?.text),
            offerValidityPeriod = numberOrNull(etChargeOfferValidity?.text),
            agreedAmount = agreedAmount,
            registrationCharges = numberOrNull(etPayRegCharges?.text),
            gstAmount = numberOrNull(etPayGstAmount?.text),
            gstApplicable = payGstApplicable,
            documentCharges = numberOrNull(etPayDocCharges?.text),
            pattaCharges = numberOrNull(etPayPattaCharges?.text),
            otherCharges = numberOrNull(etPayOtherCharges?.text),
            otherChargesApplicable = payOtherApplicable,
            advanceAmount = advanceAmount,
            balanceAmount = finance.payable.balanceAmount,
            paymentMode = textOrNull(tvBookMode?.text),
            advanceTransactionId = textOrNull(etPayTransactionId?.text),
            advancePaymentProofStorageId = advanceProofStorageId,
            advancePaymentProofFileName = advanceProofFileName,
            advanceInstrumentNo = textOrNull(etPayInstrumentNo?.text),
            advanceBankName = textOrNull(etPayBankName?.text),
            advanceBankBranch = textOrNull(etPayBankBranch?.text),
            advanceInstrumentDate = dateTextForApi(tvPayInstrumentDate?.text),
            customerPaymentCategory = parseCustomerPaymentCategory(tvPayPaymentMode?.text),
            loanAmountRequested = if (parseCustomerPaymentCategory(tvPayPaymentMode?.text) == "B")
                numberOrNull(etPayLoanAmount?.text)
            else null,
            loanBankName = if (parseCustomerPaymentCategory(tvPayPaymentMode?.text) == "B")
                textOrNull(tvPayLoanBank?.text)
            else null,
            loanBankBranch = if (parseCustomerPaymentCategory(tvPayPaymentMode?.text) == "B")
                textOrNull(tvPayLoanBranch?.text)
            else null,
            paymentPlan = payPlan,
            freePayment = payPlan == "Flexi",
            allotmentDueAmount = numberOrNull(etPayAllotDue?.text),
            allotmentDueDate = dateTextForApi(tvPayAllotDate?.text),
            secondPaymentAmount = numberOrNull(etPay2Mode?.text),
            secondPaymentDate = dateTextForApi(tvPay2Date?.text),
            thirdPaymentAmount = numberOrNull(etPay3Mode?.text),
            thirdPaymentDate = dateTextForApi(tvPay3Date?.text),
            fourthPaymentAmount = numberOrNull(etPay4Mode?.text),
            fourthPaymentDate = dateTextForApi(tvPay4Date?.text),
            preferredRegistrationDate = dateTextForApi(tvPayPrefReg?.text),
            originalAvpStaffId = bookingStaffAvp?.id,
            originalGmStaffId = bookingStaffGm?.id,
            originalSeniorManagerStaffId = bookingStaffSm?.id,
            originalBdoStaffId = bookingStaffBdo?.id,
            originalTelecallerStaffId = bookingStaffTelecaller?.id,
            aadhaar = textOrNull(etStaffAadhar?.text),
            aadhaarDocumentStorageId = aadhaarDocumentStorageId,
            aadhaarDocumentFileName = aadhaarDocumentFileName,
            aadhaarBackDocumentStorageId = aadhaarBackDocumentStorageId,
            aadhaarBackDocumentFileName = aadhaarBackDocumentFileName,
            pan = textOrNull(etStaffPancard?.text),
            panDocumentStorageId = panDocumentStorageId,
            panDocumentFileName = panDocumentFileName,
            cefFormFrontDocumentStorageId = cefFormFrontDocumentStorageId,
            cefFormFrontDocumentFileName = cefFormFrontDocumentFileName,
            cefFormBackDocumentStorageId = cefFormBackDocumentStorageId,
            cefFormBackDocumentFileName = cefFormBackDocumentFileName,
            referenceName1 = textOrNull(etStaffRefName1?.text),
            referenceMobile1 = textOrNull(etStaffRefMobile1?.text),
            referenceProfession1 = textOrNull(etStaffRefProf1?.text),
            referenceName2 = textOrNull(etStaffRefName2?.text),
            referenceMobile2 = textOrNull(etStaffRefMobile2?.text),
            referenceProfession2 = textOrNull(etStaffRefProf2?.text),
            docPreparedIn = textOrNull(tvStaffDocPrep?.text),
            status = if (staffSaveAs == SaveAs.CONFIRMED) "pending_confirmation" else "draft",
            sourceType = sourceType,
            sourceClientPlaceVisitId = cpVisitId,
            sourceSiteVisitId = siteVisitId,
        )
    }

    private fun confirmationMissingFields(bookingCost: Double?, advanceAmount: Double?): List<String> {
        val missing = mutableListOf<String>()
        fun hasText(value: CharSequence?): Boolean = textOrNull(value) != null
        fun requireText(label: String, value: CharSequence?) {
            if (!hasText(value)) missing += label
        }
        fun requirePositive(label: String, value: CharSequence?) {
            if ((numberOrNull(value) ?: 0.0) <= 0.0) missing += label
        }

        requireText("Mobile Number", textOrNull(tvFormPhone?.text) ?: textOrNull(etClientMobile?.text))
        requireText("Title", tvFormTitle?.text)
        requireText("Client Name", etFormName?.text)
        // Web parity: the client photo is required to send for approval.
        if (clientImageStorageId.isNullOrBlank()) missing += "Client Photo"
        requireText("Father / Spouse Name", etFormFather?.text)
        requireText("Date of Birth", tvFormDob?.text)
        requireText("Alternate Numbers", etFormAltNumber?.text)
        requireText("WhatsApp Number", etFormWhatsApp?.text)
        requireText("Email", etFormEmail?.text)
        requireText("Nationality", tvFormNationality?.text)
        requireText("Door No", etFormHomeDoorNo?.text)
        requireText("Street Name", etFormHomeStreet?.text)
        requireText("Address Line 1", etFormHomeAddress?.text)
        requireText("Pincode", etFormPincode?.text)
        requireText("District", etFormDistrict?.text)

        requireText("Profession", tvProfProfession?.text)
        requireText("Designation", etProfDesignation?.text)
        if (textOrNull(tvProfProfession?.text).equals("Salaried", ignoreCase = true)) {
            requireText("Department", tvProfDepartment?.text)
            if (textOrNull(tvProfDepartment?.text) == "Other") {
                requireText("Other Department", etProfOtherDepartment?.text)
            }
        }
        requireText("Income Per Annum", etProfIncome?.text)
        requireText("Office Name", etOfficeName?.text)
        requireText("Office Door No", etOfficeDoorNo?.text)
        requireText("Office Street Name", etOfficeStreet?.text)
        requireText("Office Address Line 1", etOfficeAddress?.text)

        requireText("Booking Type", tvBookType?.text)
        when (textOrNull(tvBookType?.text)) {
            "CONVERSION" -> {
                if (bookConversionManualEntry) {
                    requireText("Previous Project", etBookConversionProject?.text)
                    requireText("Previous Plot", etBookConversionPlot?.text)
                    requirePositive("Conversion Credit", etBookConversionCredit?.text)
                } else {
                    requireText("Previous Booking ID", etBookConversionSourceBooking?.text)
                }
            }
            "EXCHANGE", "INTERNAL EXCHANGE" -> {
                if (bookExchangeManualEntry) {
                    requireText("Old Project Name", etBookExchangeProject?.text)
                    requireText("Old Plot Number", etBookExchangePlot?.text)
                } else {
                    if (textOrNull(tvBookType?.text) == "INTERNAL EXCHANGE") {
                        requireText("Old Project ID", etBookExchangeLookupProject?.text)
                        requireText("Old Plot Number", etBookExchangeLookupPlot?.text)
                        requireText("Connected Mobile Number", etBookExchangeMobile?.text)
                    }
                    requireText("Source Booking ID", etBookExchangeSourceBooking?.text)
                }
                if (textOrNull(tvBookType?.text) == "EXCHANGE") {
                    requirePositive("Exchange Value", etBookExchangeValue?.text)
                }
            }
        }
        requireText("CEF No", etBookCef?.text)
        requireText("Booking Date", tvBookDate?.text)
        if (bookingProject == null) missing += "Project"
        if (bookingUnit == null && textOrNull(tvBookPlot?.text) == null) missing += "Plot"
        requireText("Property Type", tvBookProperty?.text)
        requireText("Advance Booking Payment", tvBookMode?.text)
        if (bookIsAgainstVisit == YesNo.YES) {
            requireText("SV Name", etBookSvName?.text)
            requireText("SV Mobile No.", etBookSvMobile?.text)
        }

        if (bookingCost == null || bookingCost <= 0) missing += "Booking Cost"
        requireText("Guideline Value", etChargeGuidelineValue?.text)
        if ((numberOrNull(etChargeSpecialConsideration?.text) ?: 0.0) > 0.0) {
            requireText("Discount Approved By", etChargeDiscountApprovedBy?.text)
            requireText("SC Reason", etChargeScReason?.text)
            requirePositive("SC Validity", etChargeScValidity?.text)
        }
        requireText("Promotional Offer", etChargePromoOffers?.text)
        requireText("Offer Value", etChargePromoValue?.text)
        requireText("Terms & Conditions", tvChargePromoTnc?.text)
        requireText("Registration Charges", etPayRegCharges?.text)
        requireText("GST Amount", etPayGstAmount?.text)
        requireText("Document Charges", etPayDocCharges?.text)
        requireText("Patta Charges", etPayPattaCharges?.text)
        requireText("Other Charges", etPayOtherCharges?.text)
        requireText("Customer Payment Category", tvPayPaymentMode?.text)
        if (advanceAmount == null || advanceAmount <= 0) missing += "Advance Amount"

        val bookingMode = textOrNull(tvBookMode?.text)?.uppercase(Locale.US).orEmpty()
        if (bookingMode in setOf("UPI", "NEFT", "RTGS")) {
            requireText("Transaction ID", etPayTransactionId?.text)
            if (advanceProofStorageId.isNullOrBlank()) missing += "Payment Proof"
        }
        if (bookingMode in setOf("CHEQUE", "DD")) {
            requireText(if (bookingMode == "DD") "DD No" else "Cheque No", etPayInstrumentNo?.text)
            requireText("Bank", etPayBankName?.text)
            requireText("Branch", etPayBankBranch?.text)
            requireText("Date", tvPayInstrumentDate?.text)
        }
        if (parseCustomerPaymentCategory(tvPayPaymentMode?.text) == "B") {
            requirePositive("Bank Loan Amount", etPayLoanAmount?.text)
            requireText("Bank Name", tvPayLoanBank?.text)
        }

        requireText("Payment Plan", tvPayPlan?.text)
        requireText("Allotment Due Amount", etPayAllotDue?.text)
        requireText("Allotment Due Date", tvPayAllotDate?.text)
        val finance = bookingFinanceSnapshot()
        val outstanding = BookingCalc.outstandingAfterAllotment(
            finance.payable.customerPayableAmount,
            numberOrNull(etPayAdvanceAmount?.text) ?: 0.0,
            finance.conversionCredit,
            numberOrNull(etPayAllotDue?.text) ?: 0.0,
        )
        if (!usesDynamicPaymentSchedule()) {
            val schedule = BookingCalc.standardSchedule(
                outstanding,
                numberOrNull(etPay2Mode?.text) ?: 0.0,
                numberOrNull(etPay3Mode?.text) ?: 0.0,
            )
            if (outstanding > 0) {
                requireText("2nd Payment Amount", etPay2Mode?.text)
                requireText("2nd Payment Date", tvPay2Date?.text)
            }
            if (schedule.needsThirdPayment) {
                requireText("3rd Payment Amount", etPay3Mode?.text)
                requireText("3rd Payment Date", tvPay3Date?.text)
            }
            if (schedule.needsFourthPayment) {
                requireText("4th Payment Amount", etPay4Mode?.text)
                requireText("4th Payment Date", tvPay4Date?.text)
            }
        }
        requireText("Preferred Registration Date", tvPayPrefReg?.text)

        if (bookingStaffAvp == null) missing += "Original AVP"
        if (bookingStaffGm == null) missing += "Original General Manager"
        if (bookingStaffSm == null) missing += "Original Senior Manager"
        if (bookingStaffBdo == null) missing += "Original BDO"
        if (bookingStaffTelecaller == null) missing += "Original Telecaller"
        requireText("Aadhaar Number", etStaffAadhar?.text)
        if (aadhaarDocumentStorageId.isNullOrBlank()) missing += "Aadhaar Front"
        if (aadhaarBackDocumentStorageId.isNullOrBlank()) missing += "Aadhaar Back"
        requireText("PAN Number", etStaffPancard?.text)
        if (panDocumentStorageId.isNullOrBlank()) missing += "PAN Upload"
        if (cefFormFrontDocumentStorageId.isNullOrBlank()) missing += "CEF Front"
        if (cefFormBackDocumentStorageId.isNullOrBlank()) missing += "CEF Back"
        requireText("Reference 1 — Name", etStaffRefName1?.text)
        requireText("Reference 1 — Relation", etStaffRefProf1?.text)
        requireText("Reference 1 — Mobile", etStaffRefMobile1?.text)
        requireText("Reference 2 — Name", etStaffRefName2?.text)
        requireText("Reference 2 — Relation", etStaffRefProf2?.text)
        requireText("Reference 2 — Mobile", etStaffRefMobile2?.text)
        requireText("Document to be Prepared In", tvStaffDocPrep?.text)
        return missing
    }

    private fun confirmationValidationError(bookingCost: Double?, advanceAmount: Double?): String? {
        fun digits(value: CharSequence?): String =
            value?.filter(Char::isDigit)?.toString().orEmpty()
        listOf(
            "Mobile Number" to (textOrNull(tvFormPhone?.text) ?: textOrNull(etClientMobile?.text)),
            "Alternate Numbers" to textOrNull(etFormAltNumber?.text),
            "WhatsApp Number" to textOrNull(etFormWhatsApp?.text),
            "Reference 1 Mobile" to textOrNull(etStaffRefMobile1?.text),
            "Reference 2 Mobile" to textOrNull(etStaffRefMobile2?.text),
        ).firstOrNull { (_, value) -> value != null && digits(value).length != 10 }
            ?.let { return "${it.first} must be exactly 10 digits" }
        if (bookIsAgainstVisit == YesNo.YES && digits(etBookSvMobile?.text).length != 10) {
            return "SV Mobile No. must be exactly 10 digits"
        }
        textOrNull(etBookSourceMobile?.text)?.let {
            if (digits(it).length != 10) return "Source / Reference Mobile must be exactly 10 digits"
        }
        if (textOrNull(tvBookType?.text) == "INTERNAL EXCHANGE" &&
            !bookExchangeManualEntry && digits(etBookExchangeMobile?.text).length != 10
        ) {
            return "Connected Mobile Number must be exactly 10 digits"
        }
        if (digits(etFormPincode?.text).length != 6) return "Pincode must be exactly 6 digits"
        textOrNull(etOfficePincode?.text)?.let {
            if (digits(it).length != 6) return "Office Pincode must be exactly 6 digits"
        }
        if (digits(etStaffAadhar?.text).length != 12) return "Aadhaar Number must be exactly 12 digits"
        if (textOrNull(etStaffPancard?.text)?.length != 10) return "PAN Number must be exactly 10 characters"

        val specialConsideration = numberOrNull(etChargeSpecialConsideration?.text) ?: 0.0
        if (bookingCost != null && specialConsideration > bookingCost) {
            return "Special Consideration cannot exceed the Booking Cost"
        }
        val minimumAdvance = bookingProject?.minimumAdvanceAmount
        if (minimumAdvance != null && (advanceAmount ?: 0.0) < minimumAdvance) {
            return "Advance must be at least ₹${minimumAdvance.toLong()} as set in Project Details"
        }
        val finance = bookingFinanceSnapshot()
        val totalPayable = finance.totalPayable
        if ((advanceAmount ?: 0.0) > totalPayable) {
            return "Advance cannot exceed the total payable amount"
        }
        val loanAmount = if (parseCustomerPaymentCategory(tvPayPaymentMode?.text) == "B") {
            numberOrNull(etPayLoanAmount?.text) ?: 0.0
        } else 0.0
        if (loanAmount > totalPayable) return "Bank Loan Amount cannot exceed the Total Property Cost"
        if ((advanceAmount ?: 0.0) > totalPayable - loanAmount) {
            return "Advance cannot exceed the Customer Payable Amount after excluding the bank loan"
        }
        val conversionCredit = finance.conversionCredit
        val remainingAfterAdvance = finance.payable.customerBalanceAfterAdvance
        val allotment = numberOrNull(etPayAllotDue?.text) ?: 0.0
        if (allotment > remainingAfterAdvance) {
            return "Allotment payment cannot exceed the remaining Customer Payable Amount"
        }
        val paymentRows = listOf(
            etPay2Mode to tvPay2Date,
            etPay3Mode to tvPay3Date,
            etPay4Mode to tvPay4Date,
        )
        val incompleteRow = paymentRows.firstOrNull { (amount, date) ->
            val hasAmount = !amount?.text.isNullOrBlank()
            val hasDate = !date?.text.isNullOrBlank() && dateTextForApi(date?.text) != null
            hasAmount != hasDate
        }
        if (incompleteRow != null) return "Every payment requires both an amount and a date"
        val scheduled = paymentRows.sumOf { (amount, _) -> numberOrNull(amount?.text) ?: 0.0 }
        val outstandingAfterAllotment = (remainingAfterAdvance - allotment).coerceAtLeast(0.0)
        if (scheduled > outstandingAfterAllotment) {
            return "Payment schedule cannot exceed the remaining Customer Payable Amount"
        }
        if (
            parseCustomerPaymentCategory(tvPayPaymentMode?.text) == "A" &&
            staffSaveAs == SaveAs.CONFIRMED &&
            kotlin.math.abs(scheduled - outstandingAfterAllotment) > 0.01
        ) {
            return "Payment schedule must total the remaining Customer Payable Amount"
        }
        return validatePaymentSchedule()
    }

    private fun usesDynamicPaymentSchedule(): Boolean =
        payPlan == "Flexi" || parseCustomerPaymentCategory(tvPayPaymentMode?.text) == "A"

    // ---- Persistence ------------------------------------------------
    private fun persistBooking() {
        val met = true
        btnSubmit?.let { ButtonLoader.start(it, "Saving") }

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // Standalone booking from the Bookings + button — no
                // CP visit / SV row to attach an outcome to. POST
                // straight to /api/bookings (the same web flow uses)
                // so the row lands in `bookings` and the office-side
                // approval workflow picks up from pending_gm.
                if (isStandaloneBookingMode) {
                    val request = buildBookingRequest(sourceType = "walk_in") ?: return@launch
                    val createResp = api.createBooking(
                        session.bearerToken,
                        request,
                    )
                    if (!createResp.success) {
                        finishCta(error = createResp.error ?: "Failed to create booking")
                        return@launch
                    }
                    // Push any edits the user made on the prefilled
                    // client form back to the lead so the next person
                    // sees the corrected profile.
                    pushClientEditsToLeadIfAny()
                    // Booking row landed — wipe the auto-save scratchpad
                    // so the next time this operator opens a booking
                    // form for a DIFFERENT source they start with a
                    // clean slate instead of inheriting these values.
                    clearDraftAfterSubmit()
                    setFragmentResult(
                        RESULT_KEY,
                        bundleOf(
                            KEY_CLIENT_MET to met,
                            KEY_OUTCOME to OUTCOME_BOOKING,
                            KEY_OUTCOME_NOTES to "Converted to booking",
                        ),
                    )
                    dismissAllowingStateLoss()
                    return@launch
                }

                // SV-mode booking — now uses the same booking-create
                // endpoint as the web app, with sourceSiteVisitId set so
                // the server can mark the SV converted.
                if (isSiteVisitMode) {
                    val svId = argSiteVisitId
                        ?: run {
                            finishCta(error = "Missing site visit id")
                            return@launch
                        }
                    val request = buildBookingRequest(
                        sourceType = "site_visit",
                        siteVisitId = svId,
                    ) ?: return@launch
                    val resp = api.createBooking(
                        session.bearerToken,
                        request,
                    )
                    if (!resp.success) {
                        finishCta(error = resp.error ?: "Failed to save booking")
                        return@launch
                    }
                    // Mirror the CP-mode lead push for SV-mode too —
                    // same Edit-toggle semantics, same target lead row.
                    pushClientEditsToLeadIfAny()
                    clearDraftAfterSubmit()
                    if (staffSaveAs == SaveAs.DRAFT) {
                        dismissAllowingStateLoss()
                        return@launch
                    }
                    setFragmentResult(
                        RESULT_KEY,
                        bundleOf(
                            KEY_CLIENT_MET to met,
                            KEY_OUTCOME to OUTCOME_BOOKING,
                            KEY_OUTCOME_NOTES to "Converted to booking",
                        ),
                    )
                    dismissAllowingStateLoss()
                    return@launch
                }

                val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID)
                    ?: run {
                        finishCta(error = "Missing CP visit id")
                        return@launch
                    }
                recordPendingReferral(cpVisitId)
                val metResp = geoApi.markClientMet(
                    session.bearerToken,
                    MarkClientMetRequest(id = cpVisitId, clientMet = met),
                )
                if (!metResp.success) {
                    finishCta(error = metResp.error ?: "Failed to record client met")
                    return@launch
                }

                val request = buildBookingRequest(
                    sourceType = "cp_visit",
                    cpVisitId = cpVisitId,
                ) ?: return@launch
                val outcomeResp = api.createBooking(
                    session.bearerToken,
                    request,
                )
                if (!outcomeResp.success) {
                    finishCta(error = outcomeResp.error ?: "Failed to save booking")
                    return@launch
                }
                val bookingId = outcomeResp.id
                if (bookingId.isNullOrBlank()) {
                    finishCta(error = "Booking was created without a confirmation ID. Refresh the CP before retrying.")
                    return@launch
                }
                geoApi.confirmCpConversion(
                    token = session.bearerToken,
                    cpVisitId = cpVisitId,
                    expectedOutcome = OUTCOME_BOOKING,
                    expectedLinkedId = bookingId,
                    siteVisit = false,
                )?.let { error ->
                    finishCta(error = error)
                    return@launch
                }

                // Push any field-staff edits to the prefilled client
                // form back to the lead's manualProfile. No-op when
                // the user didn't tap Edit. Best-effort — booking
                // already saved, so failures here just get logged.
                pushClientEditsToLeadIfAny()
                clearDraftAfterSubmit()

                if (staffSaveAs == SaveAs.DRAFT) {
                    dismissAllowingStateLoss()
                    return@launch
                }

                setFragmentResult(
                    RESULT_KEY,
                    bundleOf(
                        KEY_CLIENT_MET to met,
                        KEY_OUTCOME to OUTCOME_BOOKING,
                        KEY_OUTCOME_NOTES to "Converted to booking",
                    ),
                )
                dismissAllowingStateLoss()
            } catch (e: Exception) {
                // Both surfaces (the inline tvError row and the Toast)
                // are fed the SAME pre-humanized message so the operator
                // doesn't see the raw stack trace anywhere. showError
                // runs humanizeServerError internally; we mirror that
                // for the Toast which writes its text directly.
                val raw = e.message ?: "Network error"
                finishCta(error = raw)
                toastSafe(humanizeServerError(raw), Toast.LENGTH_LONG)
            }
        }
    }

    private fun finishCta(error: String) {
        btnSubmit?.let(ButtonLoader::stop)
        btnSubmit?.text = "Save Booking"
        showError(error)
    }

    /**
     * Serializes every captured field across the 7 sub-tabs into a single
     * labeled multi-line string. This is the only payload the backend's
     * setOutcome.notes endpoint accepts today — when a dedicated
     * createBooking endpoint exists, structure this as JSON instead.
     */
    private fun serializeBookingForm(): String? {
        val sb = StringBuilder()

        fun section(title: String) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("[").append(title).append("]")
        }
        fun row(label: String, v: CharSequence?) {
            val t = v?.toString()?.trim().orEmpty()
            if (t.isEmpty()) return
            sb.append("\n").append(label).append(": ").append(t)
        }

        // Client Details
        section("Booking · Client Details")
        row("Phone", tvFormPhone?.text)
        row("Title", tvFormTitle?.text)
        row("Name", etFormName?.text)
        row("Father/Spouse", etFormFather?.text)
        row("DOB", tvFormDob?.text)
        row("Anniversary", tvFormAnniversary?.text)
        row("Alt number", etFormAltNumber?.text)
        row("WhatsApp", etFormWhatsApp?.text)
        row("Email", etFormEmail?.text)
        row("Nationality", tvFormNationality?.text)
        row("Home Address", etFormHomeAddress?.text)
        row("Pincode", etFormPincode?.text)
        row("State", etFormState?.text)
        row("District", etFormDistrict?.text)
        row("Location", etFormLocation?.text)

        // Professional
        section("Booking · Professional Details")
        row("Profession", tvProfProfession?.text)
        row("Designation", etProfDesignation?.text)
        row("Income Per Annum", etProfIncome?.text)

        // Office
        section("Booking · Office Details")
        row("Office Name", etOfficeName?.text)
        row("Office Email", etOfficeEmail?.text)
        row("Office Mobile", etOfficeMobile?.text)
        row("Office Phone", etOfficePhone?.text)
        row("Office Address", etOfficeAddress?.text)

        // Booking
        section("Booking · Booking Details")
        row("Booking Type", tvBookType?.text)
        row("Source Type", tvBookSource?.text)
        row("CEF No", etBookCef?.text)
        row("Booking Date", tvBookDate?.text)
        row("Project", tvBookProject?.text)
        row("Plot", tvBookPlot?.text)
        row("Property Type", tvBookProperty?.text)
        row("Booking Mode", tvBookMode?.text)
        row("Is Against Client Visit", if (bookIsAgainstVisit == YesNo.YES) "Yes" else "No (Online Sales)")
        row("Duplicate Bookings", if (bookDuplicate) "Yes" else "No")

        // Charges
        section("Booking · Charges Details")
        row("Booking Cost", etChargeBookingCost?.text)
        row("Guideline Value", etChargeGuidelineValue?.text)
        row("Special Consideration", etChargeSpecialConsideration?.text)
        row("Discount Approved By", etChargeDiscountApprovedBy?.text)
        row("SC Reason", etChargeScReason?.text)
        row("SC Validity (days)", etChargeScValidity?.text)
        row("Promotional Offers", etChargePromoOffers?.text)
        row("Promotional Offers T&C", tvChargePromoTnc?.text)
        row("Promotional Offers Value", etChargePromoValue?.text)
        row("Offer Validity Period (days)", etChargeOfferValidity?.text)

        // Payment
        section("Booking · Payment Details")
        row("Registration Charges", etPayRegCharges?.text)
        row("GST Amount", etPayGstAmount?.text)
        row("GST If Applicable", if (payGstApplicable) "Yes" else "No")
        row("Document Charges", etPayDocCharges?.text)
        row("Other Charges", etPayOtherCharges?.text)
        row("Other Charges If Applicable", if (payOtherApplicable) "Yes" else "No")
        row("Advance Amount", etPayAdvanceAmount?.text)
        row("Payment Mode", tvPayPaymentMode?.text)
        row("Payment Plan", planLabel(payPlan))
        row("Allotment Due Amount", etPayAllotDue?.text)
        row("Allotment Due Date", tvPayAllotDate?.text)
        row("2nd Payment Mode", etPay2Mode?.text)
        row("2nd Payment Date", tvPay2Date?.text)
        row("3rd Payment Mode", etPay3Mode?.text)
        row("3rd Payment Date", tvPay3Date?.text)
        row("4th Payment Mode", etPay4Mode?.text)
        row("4th Payment Date", tvPay4Date?.text)
        row("Preferred Registration Date", tvPayPrefReg?.text)

        // Staff
        section("Booking · Staff Details")
        row("AVP", tvStaffAvp?.text)
        row("General Manager", tvStaffGm?.text)
        row("Senior Manager", tvStaffSm?.text)
        row("BDO", tvStaffBdo?.text)
        row("Telecaller", tvStaffTelecaller?.text)
        row("Aadhar", etStaffAadhar?.text)
        row("Pancard", etStaffPancard?.text)
        row("Reference Name 1", etStaffRefName1?.text)
        row("Reference Mobile 1", etStaffRefMobile1?.text)
        row("Reference Profession 1", etStaffRefProf1?.text)
        row("Reference Name 2", etStaffRefName2?.text)
        row("Reference Mobile 2", etStaffRefMobile2?.text)
        row("Reference Profession 2", etStaffRefProf2?.text)
        row("Document to be prepared in", tvStaffDocPrep?.text)
        row("Save as", if (staffSaveAs == SaveAs.DRAFT) "Draft" else "Confirmed")

        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun showError(msg: String) {
        tvError?.text = humanizeServerError(msg)
        tvError?.visibility = View.VISIBLE
    }

    private fun clearError() {
        tvError?.visibility = View.GONE
    }

    /**
     * Cleans up server-side error messages before showing them to the
     * operator. Convex throws a single big string that includes:
     *   • An "Uncaught Error: " prefix
     *   • The actual human-readable message
     *   • A stack trace ("at fnName (../convex/file.ts:LINE:COL)")
     *
     * Showing the whole blob — with code paths, line numbers, and the
     * scary "Uncaught Error" header — looks like a crash to a field
     * operator. This helper strips the noise, keeps the message, and
     * reformats the most common "missing fields" case as something a
     * non-technical user can act on.
     *
     * If the input doesn't match any known noise pattern (e.g. a
     * straightforward "Network error" Toast), it's returned unchanged.
     */
    private fun humanizeServerError(raw: String): String {
        if (raw.isBlank()) return "Something went wrong. Please try again."

        // 1) Drop everything from the first stack-trace marker onwards.
        //    Convex stack lines look like:  at name (../convex/x.ts:1:2)
        //    Splitting on a newline followed by whitespace + "at " strips
        //    them in one shot without nibbling at legitimate "at "
        //    occurrences in the message body.
        val noStack = raw.split(Regex("(?m)\\n\\s*at\\s")).firstOrNull()?.trim().orEmpty()

        // 2) Strip the "Uncaught Error:" / "Error:" / "ConvexError:" prefix.
        val noPrefix = noStack
            .replace(Regex("^(Uncaught\\s+)?(Convex)?Error:\\s*", RegexOption.IGNORE_CASE), "")
            .trim()

        // 3) Strip trailing punctuation noise so the next sentence we
        //    might append doesn't look weird.
        val clean = noPrefix.trimEnd('.', ' ', '\n')

        if (clean.isEmpty()) return "Something went wrong. Please try again."

        // 4) Reformat the most common case — "Cannot submit booking for
        //    confirmation. Missing: A, B, C." — into a clearer two-line
        //    message so the operator sees the gap at a glance instead of
        //    parsing a comma-soup string.
        val missingMatch = Regex(
            "^Cannot submit booking for confirmation\\.\\s*Missing:\\s*(.+)$",
            RegexOption.IGNORE_CASE,
        ).find(clean)
        if (missingMatch != null) {
            val fields = missingMatch.groupValues[1]
                .trimEnd('.', ' ')
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            // These fields aren't actually required to SAVE the row —
            // they're approval-workflow asks the office can fill in
            // later. Frame it that way so the operator doesn't think
            // the booking failed entirely.
            val list = if (fields.size <= 4) fields.joinToString(", ")
            else fields.take(4).joinToString(", ") + " +" + (fields.size - 4) + " more"
            return "Save the booking as Draft, or fill in: $list. The office can add these during approval."
        }

        return clean
    }

    private fun outcomeFromArg(value: String): Outcome? = when (value) {
        OUTCOME_BOOKING -> Outcome.BOOKING
        OUTCOME_SITE_VISIT -> Outcome.SITE_VISIT
        OUTCOME_POSTPONED, OUTCOME_FOLLOW_UP -> Outcome.POSTPONE
        OUTCOME_NOT_INTERESTED -> Outcome.NOT_INTERESTED
        // Map rejected → NOT_INTERESTED for the UI enum since both
        // are terminal-decline tabs; the actual outcome string saved
        // server-side stays distinct ("rejected"). This only matters
        // for the visual highlight on a resumed sheet — the
        // server-truth value isn't overwritten.
        OUTCOME_REJECTED -> Outcome.NOT_INTERESTED
        else -> null
    }

    // ── SV-via-CP locked-tab mode ───────────────────────────────────────
    //
    // The telecaller can fix a Site Visit via the "same area" routing
    // from the dialer. That path doesn't create the SV directly — it
    // creates a CP visit with a `proposedSiteVisit` payload and assigns
    // a field staff to verify with the client first. When the field
    // staff opens this sheet after meeting the client, the proper UX
    // is "you don't fill anything in, you just Reject or Confirm what
    // the telecaller already prepared". This helper detects that
    // payload and re-shapes the sheet accordingly.

    /** Only the parent decision counts; a completed travel leg is not an outcome. */
    private fun visitAlreadyDecided(visit: CpVisitDetail): Boolean =
        com.manjugroups.m_connect.ui.marketing.isCpDecisionCommitted(visit.status)

    private fun detectAndApplyLockedSvMode() {
        val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID)
        if (cpVisitId.isNullOrBlank()) {
            android.util.Log.d(LOG_TAG, "detect: no cpVisitId arg, skipping")
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // Single-visit get — replaces the historical hack of
                // pulling the full 200-row /my list just to find one row.
                // Cuts latency on sheet open from ~1-2s on a slow link
                // down to one round-trip (~100ms) AND removes the visible
                // glitch where the Booking tab body painted for one frame
                // before async detect resolved and snapped the UI to
                // locked SV. The /api/marketing/clientPlaceVisits/get
                // route was wired in a later patch — keeping the helper
                // shape identical so the rest of this method is unchanged.
                val detailResp = geoApi.getCpVisitDetail(
                    session.bearerToken,
                    cpVisitId,
                )
                if (!detailResp.success) {
                    android.util.Log.d(
                        LOG_TAG,
                        "detect: get call failed: ${detailResp.error ?: "(no error)"}",
                    )
                    return@launch
                }
                val visit = detailResp.visit
                if (visit == null) {
                    android.util.Log.d(
                        LOG_TAG,
                        "detect: cpVisitId=$cpVisitId not returned by get",
                    )
                    return@launch
                }
                // Remember the CP-assigned staff so an SV fixed from this CP
                // defaults its Site Incharge to the on-site person.
                cpAssignedStaff = visit.assignedStaff
                if (visit.isJointCpVisit()) detailSaysJointCp = true
                detailCpType = visit.cpType
                detailJointCpCategory = visit.jointCpCategory
                // Diagnostic dump of every signal we use to detect
                // "this CP came from a telecaller-fixed SV". If the
                // locked UI still doesn't activate on a known SV-fixed
                // visit, this line in logcat tells us which signal is
                // missing on the server-side row.
                android.util.Log.d(
                    LOG_TAG,
                    "detect: cpVisitId=$cpVisitId " +
                        "leadFollowUpStatus=${visit.lead?.followUpStatus} " +
                        "origin=${visit.origin} " +
                        "outcome=${visit.outcome} " +
                        "fieldVisitStatus=${visit.fieldVisit?.status} " +
                        "expectedAttendeeCount=${visit.expectedAttendeeCount} " +
                        "attendeesSize=${visit.attendees?.size ?: 0} " +
                        "foodPreferences=${visit.foodPreferences} " +
                        "vehiclePreference=${visit.vehiclePreference} " +
                        "proposed.project=${visit.proposedSiteVisit?.projectId} " +
                        "proposed.incharge=${visit.proposedSiteVisit?.inchargeStaffId} " +
                        "proposed.date=${visit.proposedSiteVisit?.scheduledDate}",
                )

                val proposed = visit.proposedSiteVisit
                val proposedMeaningful = proposed?.isMeaningful() == true
                val leadFlaggedSvFixed = visit.lead?.followUpStatus
                    ?.lowercase(Locale.getDefault())
                    ?.let { s -> s == "sv_fixed" || s.contains("sv_fixed") || s.contains("sv-fixed") }
                    ?: false
                // The telecaller-fixed SV path on web (telecaller/leads/[id]
                // page.tsx, lines 1133-1158) is the ONLY CP-create flow
                // that spreads partyArgs — expectedAttendeeCount /
                // attendees / foodPreferences / vehiclePreference — onto
                // the CP visit row. Regular CP-only creates never include
                // them, and createFromMobile / mobile-side createCpVisit
                // doesn't take those args either. So any party data on a
                // CP visit is a strong server-side fingerprint that the
                // telecaller went through "Fix Site Visit -> same area"
                // for this row.
                val hasSvFixParty =
                    (visit.expectedAttendeeCount ?: 0) > 0 ||
                        (visit.attendees?.isNotEmpty() == true) ||
                        !visit.foodPreferences.isNullOrBlank() ||
                        !visit.vehiclePreference.isNullOrBlank()
                // Strongest signal: the SV already exists and is linked (the
                // sv_cum_cp case). Confirm/Reject must lock even when the softer
                // proposed/lead/party signals are missing on this row.
                val hasConvertedSv = !visit.convertedSiteVisitId.isNullOrBlank()

                // Always seed the SV-form caches from CP context so
                // the visitor row, project picker and pickup address
                // pre-fill even on a *manually*-created CP with no
                // SV-lock signal. Locked-SV mode (below) layers on
                // top of these defaults.
                seedSvDefaultsFromCpVisit(visit)

                // Lock the sheet if ANY signal fires:
                //   1. proposedSiteVisit has at least one populated field
                //   2. The lead's followUpStatus is already "sv_fixed"
                //   3. Party data is on the CP visit row (SV-fix-only)
                if (!proposedMeaningful && !leadFlaggedSvFixed && !hasSvFixParty && !hasConvertedSv) {
                    android.util.Log.d(
                        LOG_TAG,
                        "detect: cpVisitId=$cpVisitId no SV-fix signal -> normal mode (defaults seeded)",
                    )
                    // The synchronous isSvFixedHint (applied for every sv_cum_cp
                    // row to avoid a first-paint flicker) locked the sheet to
                    // Site Visit and set outcomeChosen=true, which suppressed the
                    // outcome picker. Now that the server confirms there is NO
                    // actual SV-fix, REVERT the hint so the outcome dialog
                    // (Booking / Follow up / Not Interested / Others) opens —
                    // otherwise an sv_cum_cp with no pre-fixed SV stays stuck on a
                    // locked Site Visit with no options to choose.
                    if (svFixedHint) {
                        svFixedHint = false
                        listOf(tabBooking, tabPostpone, tabNotInterested).forEach { tab ->
                            tab.cell?.isClickable = true
                            tab.cell?.alpha = 1f
                        }
                        if (!outcomeChosen) {
                            outcomePickerDialog?.dismiss()
                            outcomePickerDialog = null
                            maybeShowOutcomePicker()
                        }
                    } else if (outcomeArgPreselected && !visitAlreadyDecided(visit)) {
                        // A caller-supplied / leaked STANDARD outcome pushed the
                        // sheet straight into a form and skipped the chooser on a
                        // still-PENDING visit (the leaked-outcome case). Reopen
                        // the "What happened with the client?" chooser so the
                        // field staff actually picks the outcome. Genuine re-opens
                        // of an already-completed visit are excluded above and keep
                        // their recorded outcome's form.
                        outcomeChosen = false
                        maybeShowOutcomePicker()
                    }
                    return@launch
                }
                val source = when {
                    proposedMeaningful -> "proposedSiteVisit"
                    leadFlaggedSvFixed -> "lead.followUpStatus=sv_fixed"
                    hasConvertedSv -> "convertedSiteVisitId"
                    else -> "partyData"
                }
                android.util.Log.d(
                    LOG_TAG,
                    "detect: cpVisitId=$cpVisitId locked SV mode (source=$source)",
                )
                // Pass the proposed payload through whenever it's
                // meaningful so the form pre-fills. Otherwise hand a
                // blank payload — the locked UX (Reject / Confirm,
                // other tabs pale) still applies, just without
                // pre-filled values.
                applyLockedSvMode(visit, proposed ?: ProposedSiteVisit())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(LOG_TAG, "detect: exception ${e.message}", e)
            }
        }
    }

    /**
     * proposedSiteVisit can be persisted as an empty object `{}` if the
     * web form was opened and abandoned, which Gson deserialises into a
     * ProposedSiteVisit with every field null. Lock the sheet only
     * when at least one meaningful field has been populated — that
     * way an empty stub doesn't accidentally hide all the other tabs.
     */
    private fun ProposedSiteVisit.isMeaningful(): Boolean {
        return !projectId.isNullOrBlank() ||
            !scheduledDate.isNullOrBlank() ||
            !scheduledTime.isNullOrBlank() ||
            !inchargeStaffId.isNullOrBlank() ||
            !hodStaffId.isNullOrBlank() ||
            !bdoStaffId.isNullOrBlank() ||
            !avpStaffId.isNullOrBlank() ||
            !gmStaffId.isNullOrBlank() ||
            !seniorManagerStaffId.isNullOrBlank()
    }

    /**
     * Seed the SV outcome form with whatever the CP visit already
     * knows — client name (first visitor = client / Self), attendees
     * the telecaller pre-set, the CP's project, and the place's
     * pickup address. Fires unconditionally on every CP detail load
     * so a manually-created CP gets the same head-start the
     * locked-SV path enjoys. applyLockedSvMode runs AFTER this and
     * can layer telecaller-pre-fixed overrides on top.
     */
    private suspend fun seedSvDefaultsFromCpVisit(visit: CpVisitDetail) {
        if (!isAdded || outcomeInteractionStarted) return

        // Client display name → first visitor name + "Self" relation.
        cachedLeadDisplayName = visit.preferredCpClientName()

        // Known contact for this CP — lets the Booking outcome open the client
        // form pre-filled (skip the "enter mobile" step). The visit lead is
        // authoritative; reconciled client/place data remains a fallback.
        cpClientPhone = visit.preferredCpClientPhone() ?: cpClientPhone
        cpClientName = cachedLeadDisplayName

        // Telecaller-pre-set attendees (rare on a pure manual CP,
        // common on the SV-fixed path) — used by renderVisitorRows.
        cachedPrefilledAttendees = visit.attendees

        // Visitor count: prefer the field the telecaller set, then
        // attendees.size, then default to 1 so the user always sees
        // at least the client/Self card pre-filled.
        val visitorCount = visit.expectedAttendeeCount ?: visit.attendees?.size ?: 0
        val effectiveCount = if (visitorCount > 0) visitorCount else 1
        // Only stamp the field if it's blank — preserves user edits
        // when they reopen the sheet.
        if (etSvVisitorCount?.text?.toString().isNullOrBlank()) {
            etSvVisitorCount?.setText(effectiveCount.toString())
        }

        // Pickup address: pull from the resolved clientPlace row.
        if (etSvPickupAddress?.text?.toString().isNullOrBlank()) {
            etSvPickupAddress?.setText(
                visit.clientPlace?.address
                    ?: visit.clientPlace?.formattedAddress
                    ?: visit.lead?.preferredArea
                    ?: "",
            )
        }
        svPickupLat = visit.clientPlace?.lat
        svPickupLng = visit.clientPlace?.lng
        svPickupMapsLink = visit.clientPlace?.googleMapsLink
        renderSvPickupPin()

        // Project picker: prefer the CP's own projectId (set by the
        // mobile/web Create CP form's Project picker), then fall back
        // to the proposedSiteVisit.projectId path that
        // applyLockedSvMode also uses. Lets a manually-created CP
        // arrive at the SV form with the project already selected.
        val cpProjectId = visit.projectId ?: visit.proposedSiteVisit?.projectId
        prefillProjectIfPossible(cpProjectId)
    }

    private suspend fun applyLockedSvMode(visit: CpVisitDetail, proposed: ProposedSiteVisit) {
        if (!isAdded) return
        lockedFromProposedSv = true
        lockedCpVisit = visit
        if (outcomeInteractionStarted) {
            if (outcomeChosen && activeOutcome == Outcome.SITE_VISIT) configureLockedSiteVisitFooter()
            return
        }

        // Preload fixed-SV data without changing the selected outcome. The
        // chooser remains visible until the staff explicitly chooses an action.

        // Pre-fill the SV form from `proposedSiteVisit` + visit-level
        //    fields (attendees, food prefs, pickup address from the
        //    client place if we have it).
        tvSvDate?.text = proposed.scheduledDate ?: visit.scheduledDate ?: ""
        tvSvTime?.text = EditableTimeFormat.toDisplay(
            proposed.scheduledTime ?: visit.scheduledTime
        )
        proposed.travelMode?.takeIf { it == "own_vehicle" || it == "cab" }?.let(::setTravelMode)
        proposed.pickupTime?.takeIf { it.isNotBlank() }?.let {
            tvSvPickupTime?.text = EditableTimeFormat.toDisplay(it)
        }

        // Cache lead + attendee context for the visitor-row auto-fill.
        // Order: visit lead → lead manual profile → reconciled client → place.
        // renderVisitorRows reads this
        // cache when expanding cards so the first row is pre-filled
        // with the lead's name + Self relation — the common case for
        // 1-visitor meetings.
        cachedLeadDisplayName = visit.preferredCpClientName()
        cachedPrefilledAttendees = visit.attendees

        val visitorCount = visit.expectedAttendeeCount ?: visit.attendees?.size ?: 0
        // Default to 1 visitor when the telecaller didn't specify and the
        // SV-fix flow doesn't carry attendees — the most common reality
        // is the lead alone, and pre-populating saves a tap.
        val effectiveVisitorCount = if (visitorCount > 0) visitorCount else 1
        etSvVisitorCount?.setText(effectiveVisitorCount.toString())
        etSvPickupAddress?.setText(
            visit.clientPlace?.address
                ?: visit.clientPlace?.formattedAddress
                ?: visit.lead?.preferredArea
                ?: "",
        )
        svPickupLat = visit.clientPlace?.lat
        svPickupLng = visit.clientPlace?.lng
        svPickupMapsLink = visit.clientPlace?.googleMapsLink
        renderSvPickupPin()

        // Resolve project + staff names from the caches (load them if
        // they're cold so the labels render as something meaningful
        // instead of "Selected").
        prefillProjectIfPossible(proposed.projectId)
        prefillSvStaff(proposed)

        // 4. SV form fields stay EDITABLE in locked mode — the CP visit
        //    staff often needs to adjust telecaller-fixed details (e.g.
        //    swap the BDO if they're not available, tweak pickup address
        //    after talking to the client, change schedule). The locked
        //    aspect is the *outcome path* — only Reject / Confirm exits
        //    are allowed (no Postpone / Booking tabs). Earlier we used
        //    applyReadOnlyToSvBody() here but that contradicted the
        //    field-staff workflow.

        if (outcomeChosen && activeOutcome == Outcome.SITE_VISIT) {
            configureLockedSiteVisitFooter()
        }

        if (com.manjugroups.m_connect.ui.marketing.shouldRefreshCpOutcomePicker(outcomeChosen, outcomeInteractionStarted)) {
            outcomePickerDialog?.dismiss()
            outcomePickerDialog = null
            maybeShowOutcomePicker()
        }
    }

    private fun configureLockedSiteVisitFooter() {
        btnSubmit?.visibility = View.GONE
        cpLockedFooter?.visibility = View.VISIBLE
        btnCpLockedReject?.visibility = View.GONE
        btnCpLockedCancel?.visibility = View.GONE
        btnCpLockedConfirm?.setOnClickListener { onLockedConfirmTap() }
    }

    private suspend fun prefillProjectIfPossible(projectId: String?) {
        if (projectId.isNullOrBlank()) return
        if (svProjectCache.isEmpty()) {
            runCatching {
                val resp = api.getMarketingProjects(session.bearerToken)
                if (resp.success && resp.projects.isNotEmpty()) {
                    svProjectCache = resp.projects
                }
            }
        }
        val match = svProjectCache.firstOrNull { it.id == projectId }
        if (outcomeInteractionStarted) return
        if (match != null) {
            svProject = match
            tvSvProject?.text = match.name ?: "Selected"
        } else {
            tvSvProject?.text = "Selected"
        }
    }

    private suspend fun prefillSvStaff(proposed: ProposedSiteVisit) {
        // Build the label-set we need to resolve. If anything is set,
        // load the staff cache once and map IDs -> names.
        val anyStaff = listOfNotNull(
            proposed.inchargeStaffId,
            proposed.hodStaffId,
            proposed.avpStaffId,
            proposed.gmStaffId,
            proposed.seniorManagerStaffId,
        )
        // Also load the staff cache when we need to default the Site Incharge
        // to the CP-assigned staff (this SV carries no incharge of its own).
        val needCpInchargeDefault =
            proposed.inchargeStaffId.isNullOrBlank() &&
                !cpAssignedStaff?.id.isNullOrBlank()
        if (anyStaff.isEmpty() && !needCpInchargeDefault) return
        if (svStaffCache.isEmpty()) {
            runCatching {
                val resp = api.getStaff(session.bearerToken, status = "active")
                svStaffCache = resp.staff
            }
        }
        fun byId(id: String?): StaffData? =
            if (id.isNullOrBlank()) null else svStaffCache.firstOrNull { it.id == id }

        if (outcomeInteractionStarted) return

        byId(proposed.inchargeStaffId)?.let { svIncharge = it; tvSvIncharge?.text = it.name ?: "Selected" }
            ?: run { if (!proposed.inchargeStaffId.isNullOrBlank()) tvSvIncharge?.text = "Selected" }
        // No Site Incharge on the SV → default it to the CP-assigned staff
        // (the on-site person). The fixer can still change it in the picker.
        if (svIncharge == null && needCpInchargeDefault) {
            byId(cpAssignedStaff?.id)?.let { svIncharge = it }
            tvSvIncharge?.text =
                svIncharge?.name ?: cpAssignedStaff?.name ?: "Selected"
        }
        byId(proposed.hodStaffId)?.let { svHod = it; tvSvHod?.text = it.name ?: "Selected" }
            ?: run { if (!proposed.hodStaffId.isNullOrBlank()) tvSvHod?.text = "Selected" }
        byId(proposed.avpStaffId)?.let { svAvp = it; tvSvAvp?.text = it.name ?: "Selected" }
            ?: run { if (!proposed.avpStaffId.isNullOrBlank()) tvSvAvp?.text = "Selected" }
        byId(proposed.gmStaffId)?.let { svGm = it; tvSvGm?.text = it.name ?: "Selected" }
            ?: run { if (!proposed.gmStaffId.isNullOrBlank()) tvSvGm?.text = "Selected" }
        byId(proposed.seniorManagerStaffId)?.let { svSm = it; tvSvSm?.text = it.name ?: "Selected" }
            ?: run { if (!proposed.seniorManagerStaffId.isNullOrBlank()) tvSvSm?.text = "Selected" }
    }

    private fun applyReadOnlyToSvBody() {
        val body = bodySiteVisit ?: return
        // 1. Explicitly NULL the click listeners on every interactive row.
        //    bindSiteVisitFields wired these in onViewCreated, and the row
        //    LinearLayouts use OutcomeFieldPillClickable which sets
        //    clickable=true in the style — so just toggling isClickable
        //    off later was racing the style. Clearing the listener is the
        //    only bulletproof block.
        val rowIds = intArrayOf(
            R.id.rowSvProject,
            R.id.rowSvDate,
            R.id.rowSvTime,
            R.id.rowSvIncharge,
            R.id.rowSvHod,
            R.id.rowSvAvp,
            R.id.rowSvGm,
            R.id.rowSvSm,
        )
        for (id in rowIds) {
            body.findViewById<View>(id)?.apply {
                setOnClickListener(null)
                isClickable = false
                isFocusable = false
                alpha = 0.7f
            }
        }

        // 2. Walk the body to disable every EditText so the address /
        //    visitor-count inputs can't be typed into either.
        fun walk(v: View) {
            if (v is EditText) {
                v.isFocusable = false
                v.isFocusableInTouchMode = false
                v.isCursorVisible = false
                v.isEnabled = false
                v.alpha = 0.7f
                v.setOnClickListener(null)
            } else if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(body)

        // 3. Pickup From segmented control — kill the travel-mode toggles.
        btnSvTravelOwn?.apply {
            setOnClickListener(null)
            isClickable = false
            isFocusable = false
            alpha = 0.7f
        }
        btnSvTravelCab?.apply {
            setOnClickListener(null)
            isClickable = false
            isFocusable = false
            alpha = 0.7f
        }

    }

    private fun onLockedConfirmTap() {
        // Two confirmation paths depending on whether the SV is already
        // materialized:
        //
        // 1. SV-cum-CP (the telecaller pre-created the SV via
        //    siteVisits.create with clientPlaceVisitId; the CP row carries
        //    `convertedSiteVisitId` pointing at the pending SV).
        //    convertCpVisitToSiteVisit is a no-op here — its early-return
        //    guard at clientPlaceVisits.ts:1363 returns the existing SV
        //    id without touching its confirmationStatus, so the linked SV
        //    stays "pending" forever and never leaves the Fixed tab on
        //    web. The correct call is setCpVisitOutcome(outcome =
        //    "interested"): the backend's setOutcome path at
        //    clientPlaceVisits.ts:1149-1168 sees outcome === "interested"
        //    AND visit.convertedSiteVisitId set, and patches the linked
        //    SV's confirmationStatus to "confirmed".
        //
        // 2. Proposed-only CP (CP carries proposedSiteVisit but no
        //    convertedSiteVisitId yet — older flows or direct CP create).
        //    Here the SV doesn't exist yet, so we keep the legacy
        //    persistSiteVisit path which calls convertCpVisitToSiteVisit
        //    to materialize the SV from the proposed payload.
        clearError()
        val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID)
            ?: return showError("Missing CP visit id")
        val convertedSvId = lockedCpVisit?.convertedSiteVisitId?.takeIf { it.isNotBlank() }
        if (convertedSvId != null) {
            persistSvCumCpConfirm(cpVisitId, convertedSvId)
        } else {
            persistSiteVisit()
        }
    }

    /**
     * SV-cum-CP picked "Site Visit" while the visit detail never loaded (the
     * open-time load failed on a weak network / 429, or had not returned yet).
     * Without the detail the sheet doesn't know the SV is already linked, so
     * it fell through to [persistSiteVisit]: convert only refills the existing
     * SV, never records the CP outcome, and the save always failed with "server
     * did not confirm the saved CP outcome". Load the detail now and take the
     * SV-cum-CP confirm path when an SV is linked.
     */
    private fun confirmSvCumCpAfterDetailReload() {
        val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID)
            ?: return showError("Missing CP visit id")
        val submit = btnSubmit
        submit?.let { ButtonLoader.start(it, "Loading") }
        viewLifecycleOwner.lifecycleScope.launch {
            val visit = runCatching { geoApi.getCpVisitDetail(session.bearerToken, cpVisitId) }
                .getOrNull()
                ?.takeIf { it.success }
                ?.visit
            if (!isAdded) return@launch
            submit?.let(ButtonLoader::stop)
            if (visit == null) {
                showError("Couldn't load this visit's details. Check the connection and try again.")
                return@launch
            }
            lockedCpVisit = visit
            if (cpAssignedStaff == null) cpAssignedStaff = visit.assignedStaff
            val linkedSvId = visit.convertedSiteVisitId?.takeIf { it.isNotBlank() }
            if (linkedSvId != null) {
                // Same footer the normal locked path uses, so the save shows its
                // loader and a second tap can't start a second convert.
                configureLockedSiteVisitFooter()
                persistSvCumCpConfirm(cpVisitId, linkedSvId)
            } else {
                persistSiteVisit()
            }
        }
    }

    /**
     * SV-cum-CP confirmation: the SV already exists (with
     * confirmationStatus="pending"), the CP needs its outcome recorded
     * as "interested" so the backend's clientPlaceVisits.setOutcome
     * gate flips the linked SV to confirmed. Distinct from the
     * proposed-only confirm path (which materializes a brand-new SV via
     * convertCpVisitToSiteVisit) because that mutation short-circuits
     * when convertedSiteVisitId is already set.
     */
    private fun persistSvCumCpConfirm(cpVisitId: String, expectedSiteVisitId: String) {
        if (cpVisitId.isBlank() || expectedSiteVisitId.isBlank()) {
            finishCtaLockedConfirm("Site visit details are incomplete. Refresh and retry.")
            return
        }
        // The pre-created SV often lacks visitors / travel mode / pickup time /
        // staff. The server refuses to confirm an incomplete SV, so send what
        // the form shows through convert first: on an existing SV it fills the
        // details instead of creating a new one.
        val project = svProject?.id ?: lockedCpVisit?.projectId ?: lockedCpVisit?.proposedSiteVisit?.projectId
        if (project.isNullOrBlank()) return showError("Please select a project")
        val date = tvSvDate?.text?.toString()?.trim().orEmpty()
        if (date.isEmpty()) return showError("Please pick a date")
        val time = tvSvTime?.text?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(EditableTimeFormat::toStorage)
        val visitors = collectVisitors()
        svDetailError(time, visitors)?.let { return showError(it) }
        val inchargeId = svIncharge?.id ?: cpAssignedStaff?.id

        btnCpLockedConfirm?.let { ButtonLoader.start(it, "Saving") }
        btnCpLockedReject?.isClickable = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val resp = geoApi.convertCpVisitToSiteVisit(
                    session.bearerToken,
                    ConvertCpVisitToSiteVisitRequest(
                        id = cpVisitId,
                        projectId = project,
                        scheduledDate = date,
                        scheduledTime = time,
                        telecallerId = session.staffId,
                        convertedByStaffId = session.staffId,
                        inchargeStaffId = inchargeId,
                        hodStaffId = svHod?.id,
                        avpStaffId = svAvp?.id,
                        gmStaffId = svGm?.id,
                        seniorManagerStaffId = svSm?.id,
                        expectedAttendeeCount = etSvVisitorCount?.text?.toString()?.toIntOrNull()
                            ?.takeIf { it > 0 },
                        attendees = visitors.takeIf { it.isNotEmpty() },
                        pickupAddress = etSvPickupAddress?.text?.toString()?.trim()
                            ?.takeIf { it.isNotEmpty() },
                        pickupLat = svPickupLat,
                        pickupLng = svPickupLng,
                        pickupGoogleMapsLink = svPickupMapsLink,
                        pickupTime = if (svTravelMode == "cab") svPickupTimeForStorage() else null,
                        travelMode = svTravelMode,
                    ),
                )
                if (!isAdded) return@launch
                if (!resp.success) {
                    finishCtaLockedConfirm(resp.error ?: "Could not save the site visit details")
                    return@launch
                }
                // Do not call setOutcome here. The verified arrival flow
                // forwards this payload to /api/geotrack/visit/complete, which
                // persists clientMet, CP outcome, linked-SV confirmation and
                // field-trip completion in order.
                setFragmentResult(
                    RESULT_KEY,
                    bundleOf(
                        KEY_CLIENT_MET to true,
                        KEY_OUTCOME to OUTCOME_SITE_VISIT,
                        KEY_OUTCOME_NOTES to "Confirmed by field staff",
                    ),
                )
                dismissAllowingStateLoss()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isAdded) return@launch
                finishCtaLockedConfirm(extractHttpErrorMessage(e) ?: e.message ?: "Network error")
            }
        }
    }

    private fun finishCtaLockedConfirm(error: String) {
        btnCpLockedConfirm?.let(ButtonLoader::stop)
        btnCpLockedConfirm?.text = "Confirm"
        btnCpLockedReject?.isClickable = true
        btnCpLockedCancel?.let(ButtonLoader::stop)
        btnCpLockedCancel?.text = "Cancel SV"
        showError(error)
    }

    private fun onLockedRejectTap() {
        // Hand off to the Rejection Case sub-sheet so the field staff
        // can capture a free-text reason ("client backed out due to
        // budget", "site location mismatch", etc.). That sheet fires
        // the same markClientMet + setCpVisitOutcome(not_interested)
        // chain we used to invoke directly here, but with the reason
        // shipped as the outcome notes so back-office surfaces have
        // context. On success it re-emits this sheet's RESULT_KEY so
        // the upstream TripNavigationFragment flow continues as
        // before — no caller change needed.
        clearError()
        val cpVisitId = arguments?.getString(ARG_CP_VISIT_ID)
            ?: return showError("Missing CP visit id")

        // Listen on the reason sheet's RESULT_KEY (a distinct key from
        // this sheet's own RESULT_KEY so re-broadcasting can't loop).
        // When the reason sheet succeeds we forward the result upstream
        // on our own key so the TripNavigationFragment listener — which
        // expects CompleteCpVisitBottomSheet.RESULT_KEY — fires
        // exactly as it always did, and then dismiss this sheet too.
        parentFragmentManager.setFragmentResultListener(
            RejectReasonBottomSheet.RESULT_KEY,
            this,
        ) { _, bundle ->
            val outcome = bundle.getString(RejectReasonBottomSheet.KEY_OUTCOME)
            if (outcome == OUTCOME_REJECTED) {
                setFragmentResult(
                    RESULT_KEY,
                    bundleOf(
                        KEY_CLIENT_MET to true,
                        KEY_OUTCOME to OUTCOME_REJECTED,
                    ),
                )
                dismissAllowingStateLoss()
            } else if (!outcomeChosen) {
                maybeShowOutcomePicker()
            }
        }

        RejectReasonBottomSheet
            .newInstance(cpVisitId)
            .showOnce(parentFragmentManager, "cp_reject_reason")
    }

    companion object {
        private const val LOG_TAG = "CpOutcomeSheet"
        const val RESULT_KEY = "cp_visit_complete_result"
        const val KEY_CLIENT_MET = "clientMet"
        const val KEY_OUTCOME = "outcome"
        const val KEY_OUTCOME_NOTES = "outcomeNotes"
        const val KEY_POSTPONE_REASONS = "postponeReasons"
        const val KEY_FOLLOW_UP_DATE = "followUpDate"
        const val KEY_FOLLOW_UP_TIME = "followUpTime"
        const val KEY_REVISIT_STATUS = "revisitStatus"
        const val KEY_REVISIT_REASON = "revisitReason"
        const val KEY_REVISIT_DATE = "revisitDate"
        const val KEY_REVISIT_TIME = "revisitTime"
        const val KEY_REVISIT_VISIT_ID = "revisitVisitId"
        const val KEY_REVISIT_ERROR = "revisitError"
        private const val RESULT_KEY_GENERIC_DATE = "cp_visit_generic_date"
        private const val ARG_CP_VISIT_ID = "arg_cp_visit_id"
        private const val ARG_CP_CLIENT_MET = "arg_cp_client_met"
        private const val ARG_CP_OUTCOME = "arg_cp_outcome"
        private const val ARG_CP_TYPE = "arg_cp_type"
        private const val ARG_CP_CLIENT_PHONE = "arg_cp_client_phone"
        private const val ARG_JOINT_CTA_MODE = "arg_joint_cta_mode"
        private const val ARG_JOINT_OUTCOME_SUMMARY = "arg_joint_outcome_summary"
        private const val JOINT_CTA_SEND_REVIEW = "send_review"
        private const val JOINT_CTA_COMPLETE = "complete_review"
        // Pre-pass from TripNavigationFragment when the upstream
        // reconcile already determined this CP came from a telecaller-
        // fixed SV. Lets us avoid the brief Booking-tab flash while the
        // sheet's own detect call resolves.
        private const val ARG_IS_SV_FIXED_HINT = "arg_is_sv_fixed_hint"
        // Pure-SV outcome mode — set by [forSiteVisit] when the sheet
        // is opened from the SV Trip Details "Complete Outcome" CTA.
        // Mutually exclusive with the CP path; presence of this arg
        // flips isSiteVisitMode true.
        private const val ARG_SITE_VISIT_ID = "arg_site_visit_id"
        private const val ARG_SITE_VISIT_LOCKED_OUTCOME = "arg_site_visit_locked_outcome"
        // Standalone booking creation mode — set by [forStandaloneBooking]
        // when the sheet is opened from the Bookings list + button.
        // No visit to attach to; persistBooking POSTs to /api/bookings
        // instead of the CP / SV outcome paths.
        private const val ARG_STANDALONE_BOOKING = "arg_standalone_booking"
        private const val ARG_STANDALONE_PROJECT_ID = "arg_standalone_project_id"
        private const val ARG_STANDALONE_PROJECT_NAME = "arg_standalone_project_name"
        private const val ARG_STANDALONE_UNIT_ID = "arg_standalone_unit_id"
        private const val ARG_STANDALONE_UNIT_NUMBER = "arg_standalone_unit_number"
        private const val ARG_STANDALONE_UNIT_TYPE = "arg_standalone_unit_type"
        private const val ARG_STANDALONE_CUSTOMER_PHONE = "arg_standalone_customer_phone"
        private const val ARG_STANDALONE_CUSTOMER_NAME = "arg_standalone_customer_name"
        private const val BOOKING_DATE_BACK_DAYS = 7L
        // Booking source auto-mapping keys (web automaticSourcePrefill keys).
        private const val SOURCE_KEY_CLIENT_SOURCE = "clientSource"
        private const val SOURCE_KEY_CLIENT_SOURCE_NAME = "clientSourceName"
        private const val SOURCE_KEY_CLIENT_SOURCE_MOBILE = "clientSourceMobile"
        private const val SOURCE_KEY_SECONDARY_CAMPAIGN = "secondaryCampaign"
        /** Picker row that opens "type your own" (bank / branch). */
        private const val TYPE_OWN_VALUE = "__type_own__"
        private const val DAY_MILLIS = 86_400_000L

        private const val OUTCOME_BOOKING = "converted_to_booking"
        private const val OUTCOME_SITE_VISIT = "converted_to_site_visit"
        // SV-cum-CP confirm path: emitted when the field staff taps the
        // locked-mode Confirm button on a CP that already has a linked
        // SV (convertedSiteVisitId set). Triggers the web's
        // clientPlaceVisits.setOutcome path to flip the linked SV's
        // confirmationStatus from "pending" to "confirmed" so it leaves
        // the Fixed tab.
        private const val OUTCOME_INTERESTED = "interested"
        private const val OUTCOME_POSTPONED = "postponed"
        private const val OUTCOME_FOLLOW_UP = "follow_up"
        private const val OUTCOME_NOT_INTERESTED = "not_interested"
        private const val OUTCOME_OTHER = "other"
        // SV-cum-CP rejection (distinct from not_interested). Set by
        // the RejectReasonBottomSheet sub-flow with the captured reason
        // shipped as notes; Convex outcomeValidator was extended to
        // accept this value.
        private const val OUTCOME_REJECTED = "rejected"

        // siteVisits.setOutcome accepts a subset of CP outcome strings.
        // Booking outcome translates to the SV's "converted_to_booking"
        // value — the actual booking row creation is deferred to the
        // office side until the mobile plot picker is real.
        private const val OUTCOME_SV_CONVERTED_TO_BOOKING = "converted_to_booking"

        fun newInstance(
            cpVisitId: String,
            cpClientMet: Boolean? = null,
            cpOutcome: String? = null,
            isSvFixedHint: Boolean = false,
            cpType: String? = null,
            cpClientPhone: String? = null,
            jointCtaMode: String? = null,
            jointOutcomeSummary: String? = null,
        ): CompleteCpVisitBottomSheet =
            CompleteCpVisitBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_CP_VISIT_ID, cpVisitId)
                    if (cpClientMet != null) putBoolean(ARG_CP_CLIENT_MET, cpClientMet)
                    if (!cpOutcome.isNullOrBlank()) putString(ARG_CP_OUTCOME, cpOutcome)
                    if (isSvFixedHint) putBoolean(ARG_IS_SV_FIXED_HINT, true)
                    if (!cpType.isNullOrBlank()) putString(ARG_CP_TYPE, cpType)
                    if (!cpClientPhone.isNullOrBlank()) {
                        putString(ARG_CP_CLIENT_PHONE, cpClientPhone)
                    }
                    if (!jointCtaMode.isNullOrBlank()) putString(ARG_JOINT_CTA_MODE, jointCtaMode)
                    if (!jointOutcomeSummary.isNullOrBlank()) {
                        putString(ARG_JOINT_OUTCOME_SUMMARY, jointOutcomeSummary)
                    }
                }
            }

        /**
         * Factory for the pure-SV outcome flow. The sheet renders the
         * same Booking / Postpone / Not Interested tabs but locks the
         * Site Visit tab (this row IS already a site visit), and all
         * persistence routes to /api/marketing/siteVisits/... endpoints.
         */
        fun forSiteVisit(
            siteVisitId: String,
            initialOutcome: String? = null,
        ): CompleteCpVisitBottomSheet =
            CompleteCpVisitBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_SITE_VISIT_ID, siteVisitId)
                    if (!initialOutcome.isNullOrBlank()) {
                        putString(ARG_SITE_VISIT_LOCKED_OUTCOME, initialOutcome)
                    }
                }
            }

        /**
         * Factory for standalone booking creation from the Bookings
         * list + button. Sheet locks to the Booking outcome (Site
         * Visit / Postpone / Not Interested top tabs are faded and
         * disabled), and Save Booking POSTs to /api/bookings via
         * api.createBooking — same endpoint the web booking form
         * hits, so the new row syncs through the existing approval
         * workflow.
         */
        fun forStandaloneBooking(
            projectId: String? = null,
            projectName: String? = null,
            unitId: String? = null,
            unitNumber: String? = null,
            // Layout map "Book this plot" (web parity): the plot's type and
            // the customer typed on the plot or the hold's customer.
            unitType: String? = null,
            customerPhone: String? = null,
            customerName: String? = null,
        ): CompleteCpVisitBottomSheet =
            CompleteCpVisitBottomSheet().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_STANDALONE_BOOKING, true)
                    projectId?.let { putString(ARG_STANDALONE_PROJECT_ID, it) }
                    projectName?.let { putString(ARG_STANDALONE_PROJECT_NAME, it) }
                    unitId?.let { putString(ARG_STANDALONE_UNIT_ID, it) }
                    unitNumber?.let { putString(ARG_STANDALONE_UNIT_NUMBER, it) }
                    unitType?.takeIf { it.isNotBlank() }?.let { putString(ARG_STANDALONE_UNIT_TYPE, it) }
                    customerPhone?.takeIf { it.isNotBlank() }?.let { putString(ARG_STANDALONE_CUSTOMER_PHONE, it) }
                    customerName?.takeIf { it.isNotBlank() }?.let { putString(ARG_STANDALONE_CUSTOMER_NAME, it) }
                }
            }
    }
}
