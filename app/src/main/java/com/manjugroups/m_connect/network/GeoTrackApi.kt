package com.manjugroups.m_connect.network

import com.manjugroups.m_connect.BuildConfig
import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.annotations.JsonAdapter
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.*
import java.util.concurrent.TimeUnit
import java.lang.reflect.Type

interface GeoTrackApi {

    // ── Direct tracking session recovery ──

    @GET
    suspend fun getCurrentTrackingSession(
        @Header("Authorization") token: String,
        @Url url: String = DIRECT_CURRENT_SESSION_URL,
        // Fallback identity for when the bearer token no longer resolves on the
        // geo service (auth-disabled mode answers 400 "staffId is required").
        // A valid token still wins server-side, so this never widens access.
        @Query("staffId") staffId: String? = null,
    ): DirectTrackingSessionResponse

    // ── Location ──

    @POST
    suspend fun pushBatch(
        @Url url: String = DIRECT_LOCATION_BATCH_URL,
        @Header("Authorization") token: String,
        @Header("Idempotency-Key") idempotencyKey: String,
        @Body body: PushBatchRequest
    ): GeoTrackResponse

    // ── Heartbeat ──

    @POST
    suspend fun heartbeat(
        @Url url: String = DIRECT_HEARTBEAT_URL,
        @Header("Authorization") token: String,
        @Header("Idempotency-Key") idempotencyKey: String,
        @Body body: HeartbeatRequest
    ): GeoTrackResponse

    // ── Tamper ──

    @POST
    suspend fun reportTamper(
        @Url url: String = DIRECT_TAMPER_URL,
        @Header("Authorization") token: String,
        @Header("Idempotency-Key") idempotencyKey: String,
        @Body body: TamperReportRequest
    ): GeoTrackResponse

    @POST
    suspend fun startDirectTracking(
        @Url url: String = DIRECT_START_URL,
        @Header("Authorization") token: String,
        @Header("Idempotency-Key") idempotencyKey: String,
        @Body body: DirectTrackingStartRequest,
    ): DirectTrackingSessionResponse

    @POST
    suspend fun stopDirectTracking(
        @Url url: String = DIRECT_STOP_URL,
        @Header("Authorization") token: String,
        @Header("Idempotency-Key") idempotencyKey: String,
        @Body body: DirectTrackingStopRequest,
    ): DirectTrackingSessionResponse

    // ── Visits / Trips ──

    @GET("api/geotrack/assigned-places")
    suspend fun getAssignedPlaces(
        @Header("Authorization") token: String
    ): AssignedPlacesResponse

    @GET("api/geotrack/today-visits")
    suspend fun getTodayVisits(
        @Header("Authorization") token: String,
        @Query("date") date: String
    ): TodayVisitsResponse

    @GET("api/sitevisits/my")
    suspend fun getMySiteVisits(
        @Header("Authorization") token: String,
        @Query("fromDate") fromDate: String? = null,
        @Query("toDate") toDate: String? = null,
        @Query("projectId") projectId: String? = null,
        @Query("telecallerStaffId") telecallerStaffId: String? = null,
        @Query("assignedStaffId") assignedStaffId: String? = null,
        @Query("status") status: String? = null,
        @Query("search") search: String? = null,
        @Query("cursor") cursor: String? = null,
        @Query("pageSize") pageSize: Int? = null,
    ): MySiteVisitsResponse

    @GET("api/marketing/projects")
    suspend fun getMarketingProjects(
        @Header("Authorization") token: String
    ): MarketingProjectsResponse

    @GET
    suspend fun searchPlaces(
        @Header("Authorization") token: String,
        @Url url: String = DIRECT_PLACE_SEARCH_URL,
        @Query("q") query: String,
    ): PlaceSearchResponse

    @GET
    suspend fun getLiveStatus(
        @Header("Authorization") token: String,
        @Url url: String = DIRECT_LIVE_URL,
    ): LiveStatusResponse

    @POST("api/geotrack/visit/create")
    suspend fun createVisit(
        @Header("Authorization") token: String,
        @Body body: CreateVisitRequest
    ): CreateVisitResponse

    @POST("api/geotrack/visit/start")
    suspend fun startVisit(
        @Header("Authorization") token: String,
        @Body body: StartVisitRequest
    ): GeoTrackResponse

    @POST("api/geotrack/visit/complete")
    suspend fun completeVisit(
        @Header("Authorization") token: String,
        @Body body: CompleteVisitRequest
    ): GeoTrackResponse

    @GET("api/mms-fleet/driver/trips")
    suspend fun getMmsFleetDriverTrips(
        @Header("Authorization") token: String
    ): MmsFleetDriverTripsResponse

    @POST("api/mms-fleet/driver/arrive")
    suspend fun markMmsFleetDriverArrived(
        @Header("Authorization") token: String,
        @Body body: MmsFleetDriverSiteVisitRequest
    ): MmsFleetDriverActionResponse

    @POST("api/mms-fleet/driver/start")
    suspend fun startMmsFleetDriverTrip(
        @Header("Authorization") token: String,
        @Body body: MmsFleetDriverStartRequest
    ): MmsFleetDriverActionResponse

    @POST("api/mms-fleet/driver/on-site")
    suspend fun markMmsFleetDriverOnSite(
        @Header("Authorization") token: String,
        @Body body: MmsFleetDriverSiteVisitRequest
    ): MmsFleetDriverActionResponse

    @POST("api/mms-fleet/driver/picked-from-site")
    suspend fun markMmsFleetDriverPickedFromSite(
        @Header("Authorization") token: String,
        @Body body: MmsFleetDriverSiteVisitRequest
    ): MmsFleetDriverActionResponse

    @POST("api/mms-fleet/driver/end")
    suspend fun endMmsFleetDriverTrip(
        @Header("Authorization") token: String,
        @Body body: MmsFleetDriverEndRequest
    ): MmsFleetDriverActionResponse

    @POST
    suspend fun getRoute(
        @Header("Authorization") token: String,
        @Body body: RouteRequest,
        @Url url: String = DIRECT_ROUTE_URL,
    ): RouteResponse

    @POST
    suspend fun geocodeAddress(
        @Header("Authorization") token: String,
        @Body body: GeocodeAddressRequest,
        @Url url: String = DIRECT_GEOCODE_URL,
    ): GeocodeAddressResponse

    @POST("api/geotrack/visit/arrival-otp/request")
    suspend fun requestArrivalOtp(
        @Header("Authorization") token: String,
        @Body body: ArrivalOtpRequestBody
    ): ArrivalOtpRequestResponse

    @POST("api/geotrack/visit/arrival-otp/verify")
    suspend fun verifyArrivalOtp(
        @Header("Authorization") token: String,
        @Body body: ArrivalOtpVerifyBody
    ): ArrivalOtpVerifyResponse

    @POST("api/geotrack/visit/arrival-otp/cancel")
    suspend fun cancelArrivalOtp(
        @Header("Authorization") token: String,
        @Body body: ArrivalOtpCancelBody
    ): GeoTrackResponse

    // ── KOS-37: marketing CP-visit decisions from mobile ──

    @POST("api/marketing/clientPlaceVisits/markClientMet")
    suspend fun markClientMet(
        @Header("Authorization") token: String,
        @Body body: MarkClientMetRequest
    ): GeoTrackResponse

    /**
     * SV cum CP for a client who is out of station: no CP is created, a pending
     * handoff goes to the GM to confirm on mobile (same as the telecaller Fix
     * Site Visit on web).
     */
    @POST("api/marketing/outOfStationHandoffs/request")
    suspend fun requestOutOfStationHandoff(
        @Header("Authorization") token: String,
        @Body body: OutOfStationHandoffRequest
    ): OutOfStationHandoffResponse

    @POST("api/marketing/clientPlaceVisits/create")
    suspend fun createCpVisit(
        @Header("Authorization") token: String,
        @Header("Idempotency-Key") requestId: String,
        @Body body: CreateCpVisitRequest
    ): CreateCpVisitResponse

    /**
     * Mobile-safe SV scheduler. The backend owns the multi-row transaction:
     * Direct SV creates a visit, Same Area creates its verification CP + SV,
     * and Outstation/Immediate creates the GM handoff. This must not be split
     * into several phone-side requests because a dropped connection could
     * otherwise leave an orphan lead, client, CP, or SV.
     */
    @POST("api/marketing/siteVisits/create")
    suspend fun createSiteVisit(
        @Header("Authorization") token: String,
        @Body body: CreateSiteVisitRequest,
    ): CreateSiteVisitResponse

    @POST("api/marketing/clientPlaceVisits/setOutcome")
    suspend fun setCpVisitOutcome(
        @Header("Authorization") token: String,
        @Body body: SetOutcomeRequest
    ): GeoTrackResponse

    /**
     * Idempotently creates/links a referred client discovered during a New
     * Client CP. The server derives the referrer from the CP visit instead of
     * trusting a client name supplied by the device.
     */
    @POST("api/marketing/clientPlaceVisits/referral")
    suspend fun recordCpReferral(
        @Header("Authorization") token: String,
        @Header("Idempotency-Key") requestId: String,
        @Body body: RecordCpReferralRequest,
    ): GeoTrackResponse

    // Cancel an assigned CP visit (SV-cum-CP client no-show / withdrawal). The
    // backend closes the row, its spawned field visit and the daily task.
    @POST("api/marketing/clientPlaceVisits/cancel")
    suspend fun cancelCpVisit(
        @Header("Authorization") token: String,
        @Body body: CancelCpVisitRequest
    ): GeoTrackResponse

    // Out-of-geofence CP completion GM approval queue.
    @GET("api/marketing/cp-visits/pending-approvals")
    suspend fun getPendingCpApprovals(
        @Header("Authorization") token: String,
        // team | all (same views as the web CP Approval page); null = widest allowed.
        @Query("scope") scope: String? = null,
    ): CpApprovalsResponse

    @GET("api/marketing/cp-visits/approval-route")
    suspend fun getCpApprovalRoute(
        @Header("Authorization") token: String,
        @Query("id") id: String,
    ): CpApprovalRouteResponse

    // Read-only CP trip map data: each involved staff member's latest
    // heartbeat fix plus their travelled path + distance in their own trip
    // window (both staff on a Joint CP). Scoped server-side to viewers who
    // can see the CP in their CP list. Absent on servers that predate it
    // (404); callers then fall back to the direct geo reads.
    @GET("api/marketing/cp-visits/staff-tracks")
    suspend fun getCpStaffTracks(
        @Header("Authorization") token: String,
        @Query("id") id: String,
    ): CpStaffTracksResponse

    // Latest heartbeat rows for specific staff. Same endpoint as
    // getLiveStatus, but with a model whose timestamps accept the geo
    // service's RFC3339 strings and whose optional fields are nullable.
    @GET
    suspend fun getLiveStatusForStaff(
        @Header("Authorization") token: String,
        @Url url: String = DIRECT_LIVE_URL,
        @Query("staffIds") staffIds: String,
    ): CpLiveStatusResponse

    @POST("api/marketing/cp-visits/approve")
    suspend fun approveCpCompletion(
        @Header("Authorization") token: String,
        @Body body: CpApprovalActionRequest,
    ): GeoTrackResponse

    @POST("api/marketing/cp-visits/reject")
    suspend fun rejectCpCompletion(
        @Header("Authorization") token: String,
        @Body body: CpApprovalRejectRequest,
    ): GeoTrackResponse

    // Stashes the staff's out-of-geofence reason on the visit (shown to the GM).
    // "The client won't give me the OTP." Messages the assigned GM over chat
    // with the visit context and the code itself so they can read it back.
    @POST("api/marketing/cp-visits/otp-assist")
    suspend fun requestCpOtpAssist(
        @Header("Authorization") token: String,
        @Body body: CpOtpAssistRequest,
    ): CpOtpAssistResponse

    // The other half of the same problem, from the manager's side: an AVP/GM
    // reads their own team member's live arrival OTP back to them instead of
    // the staff escalating to the tech team. Gated INSIDE the Convex mutation
    // by `marketing.cpVisits.revealOtp` plus a reporting-hierarchy scope, and
    // audited there on both view and copy — the route carries no permission
    // logic of its own and cannot widen it.
    @POST("api/marketing/cp-visits/reveal-otp")
    suspend fun revealCpArrivalOtp(
        @Header("Authorization") token: String,
        @Body body: CpOtpRevealRequest,
    ): CpOtpRevealResponse

    // Separate audit record, so "who looked" and "who took the code away" are
    // distinguishable after the fact. The scope is re-checked server-side: a
    // fieldVisitId returned by an earlier reveal is not a capability.
    @POST("api/marketing/cp-visits/reveal-otp/copied")
    suspend fun recordCpArrivalOtpCopied(
        @Header("Authorization") token: String,
        @Body body: CpOtpRevealCopiedRequest,
    ): GeoTrackResponse

    @POST("api/marketing/cp-visits/geofence-remark")
    suspend fun setCpGeofenceRemark(
        @Header("Authorization") token: String,
        @Body body: CpGeofenceRemarkRequest,
    ): GeoTrackResponse

    @POST("api/marketing/clientPlaceVisits/convertToSiteVisit")
    suspend fun convertCpVisitToSiteVisit(
        @Header("Authorization") token: String,
        @Body body: ConvertCpVisitToSiteVisitRequest
    ): ConvertCpVisitToSiteVisitResponse

    // ── Address service — paste → OpenAI parse, autocomplete, place ──
    // Drives the unified address widget on the CP create form (and
    // every other form once the rollout finishes). Bearer-auth. Mirror
    // the web /api/address/* endpoints.

    @POST("api/address/parse")
    suspend fun parseAddress(
        @Header("Authorization") token: String,
        @Body body: AddressParseRequest,
    ): AddressParseResponse

    @GET("api/address/autocomplete")
    suspend fun autocompleteAddress(
        @Header("Authorization") token: String,
        @Query("q") query: String,
        @Query("sessionToken") sessionToken: String? = null,
    ): AddressAutocompleteResponse

    @GET("api/address/place")
    suspend fun resolveAddressPlace(
        @Header("Authorization") token: String,
        @Query("placeId") placeId: String? = null,
        @Query("lat") lat: Double? = null,
        @Query("lng") lng: Double? = null,
        @Query("sessionToken") sessionToken: String? = null,
    ): AddressPlaceResponse

    // ── Collection CP — post-sales lookup + collection submit ──
    // Drives both the creation-side gate (no completed booking →
    // block selecting "Collection CP") and the in-trip Payment
    // Entry sheet (lists bookings to collect against, then writes a
    // customerCollections row in `pending_accounts` for Accounts).

    @GET("api/postsales/cases/byMobile")
    suspend fun getPostSaleCasesByMobile(
        @Header("Authorization") token: String,
        @Query("mobile") mobile: String,
    ): PostSaleCasesByMobileResponse

    // Powers the Collection Creations sheet's Select Booking
    // dropdown. Returns the same trimmed PostSaleCaseSummary shape so
    // the mobile DTO is reused.
    @GET("api/postsales/cases/list")
    suspend fun listOpenBookings(
        @Header("Authorization") token: String,
    ): PostSaleCasesByMobileResponse

    @POST("api/postsales/collections/submit")
    suspend fun submitCustomerCollection(
        @Header("Authorization") token: String,
        @Body body: SubmitCollectionRequest,
    ): SubmitCollectionResponse

    // Collector self-correction while still pending Accounts. Backend enforces
    // collector-ownership + pending status and stamps collectorEditedAt.
    @POST("api/postsales/collections/correct")
    suspend fun correctCustomerCollection(
        @Header("Authorization") token: String,
        @Body body: CorrectCollectionRequest,
    ): VerifyCollectionResponse

    // ── Collections: Library list + Accounts verification queue ─────
    // Wraps customerCollections.listByStaff / listForAccounts so the
    // two new Library screens (Sales-Executive Collections + Accounts
    // Post-Sales Verification) can populate without going through the
    // Convex JS client. Approve / reject hit updateVerification with
    // the bearer-auth caller stamped as verifiedByStaffId.

    // `cursor` is the previous response's nextCursor, sent as a string so
    // Retrofit can't reformat the creation-time value into something the
    // backend parses differently. Omit it for the first page.
    @GET("api/postsales/collections/my")
    suspend fun listMyCustomerCollections(
        @Header("Authorization") token: String,
        @Query("verificationStatus") verificationStatus: String? = null,
        @Query("cursor") cursor: String? = null,
        @Query("pageSize") pageSize: Int? = null,
    ): CustomerCollectionsListResponse

    @GET("api/postsales/collections/for-accounts")
    suspend fun listCustomerCollectionsForAccounts(
        @Header("Authorization") token: String,
    ): CustomerCollectionsListResponse

    @POST("api/postsales/collections/approve")
    suspend fun approveCustomerCollection(
        @Header("Authorization") token: String,
        @Body body: ApproveCollectionRequest,
    ): VerifyCollectionResponse

    @POST("api/postsales/collections/reject")
    suspend fun rejectCustomerCollection(
        @Header("Authorization") token: String,
        @Body body: RejectCollectionRequest,
    ): VerifyCollectionResponse

    // ── Loan Desk: 3-role workflow ──────────────────────────────────
    // Sales Team submits with 4 documents; Legal Manager assigns the
    // case to a Legal Team staffer (server-side guard ensures only the
    // assignee can act); Legal Team accepts or rejects with required
    // remarks. See convex/postSales.ts for the state machine.

    /** POST /api/postsales/loans/upload-document — attach an uploaded
     *  (scanned-PDF) document to ONE checklist slot of a loan case.
     *  Upload the bytes first via /api/storage/upload; send the
     *  storageId here. Wraps postSales.setLoanChecklistDocument, the
     *  same mutation the web Loan Desk uses, so per-slot uploads
     *  persist server-side without re-submitting the whole set. */
    @POST("api/postsales/loans/upload-document")
    suspend fun uploadLoanDocument(
        @Header("Authorization") token: String,
        @Body body: UploadLoanDocumentRequest,
    ): UploadLoanDocumentResponse

    @Multipart
    @POST("api/postsales/loans/upload-document")
    suspend fun uploadLoanDocumentFile(
        @Header("Authorization") token: String,
        @Part("loanCaseId") loanCaseId: RequestBody?,
        @Part("label") label: RequestBody,
        @Part file: MultipartBody.Part,
        @Part("fileName") fileName: RequestBody,
        @Part("requestId") requestId: RequestBody?,
    ): UploadLoanDocumentResponse

    /** Removes one checklist attachment. The backend must update the loan
     * case atomically and may delete the storage blob when it is unreferenced. */
    @POST("api/postsales/loans/delete-document")
    suspend fun deleteLoanDocument(
        @Header("Authorization") token: String,
        @Body body: DeleteLoanDocumentRequest,
    ): LoanDocumentMutationResponse

    @GET("api/postsales/loans/forSales")
    suspend fun listLoanDeskForSales(
        @Header("Authorization") token: String,
        @Query("staffId") staffId: String? = null,
    ): LoanDeskCasesResponse

    @GET("api/postsales/loans/forLegalManager")
    suspend fun listLoanDeskForLegalManager(
        @Header("Authorization") token: String,
    ): LoanDeskCasesResponse

    @GET("api/postsales/loans/forLegalTeam")
    suspend fun listLoanDeskForLegalTeam(
        @Header("Authorization") token: String,
    ): LoanDeskCasesResponse

    @GET("api/postsales/loans/legalStaff")
    suspend fun listLegalStaffForLoanDesk(
        @Header("Authorization") token: String,
    ): LegalStaffListResponse

    @POST("api/postsales/loans/submit")
    suspend fun submitLoanRequest(
        @Header("Authorization") token: String,
        @Body body: SubmitLoanRequest,
    ): LoanCaseEnvelope

    @POST("api/postsales/loans/assign")
    suspend fun assignLoanToLegalStaff(
        @Header("Authorization") token: String,
        @Body body: AssignLoanRequest,
    ): LoanCaseEnvelope

    @POST("api/postsales/loans/accept")
    suspend fun legalAcceptLoan(
        @Header("Authorization") token: String,
        @Body body: LoanCaseIdBody,
    ): LoanCaseEnvelope

    @POST("api/postsales/loans/reject")
    suspend fun legalRejectLoan(
        @Header("Authorization") token: String,
        @Body body: LegalRejectLoanRequest,
    ): LoanCaseEnvelope

    // ── Site Visits (mobile outcome sheet) ──────────────────────────
    // The CompleteCpVisitBottomSheet drives the same outcome capture
    // for pure-SV visits (not CP-converted). These wrappers mirror
    // the CP setOutcome / convertToSiteVisit shape but write to the
    // new siteVisits table.

    @POST("api/marketing/siteVisits/setOutcome")
    suspend fun setSiteVisitOutcome(
        @Header("Authorization") token: String,
        @Body body: SetSiteVisitOutcomeRequest,
    ): GeoTrackResponse

    @POST("api/marketing/siteVisits/scanQr")
    suspend fun scanSiteVisitQr(
        @Header("Authorization") token: String,
        @Body body: SiteVisitQrScanRequest,
    ): SiteVisitQrScanResponse

    /** QR scan → On Site (In Time), with the phone's GPS when it has one. */
    @POST("api/marketing/siteVisits/markOnCounselling")
    suspend fun markSiteVisitOnCounselling(
        @Header("Authorization") token: String,
        @Body body: SiteVisitOnSiteRequest,
    ): GeoTrackResponse

    // ── SV & CP update flow (MMS-278) ──────────────────────────────
    /** Outcome questions saved before the Booking / Booking Follow Up sheet. */
    @POST("api/marketing/siteVisits/outcomeAnswers")
    suspend fun saveSiteVisitOutcomeAnswers(
        @Header("Authorization") token: String,
        @Body body: SiteVisitOutcomeAnswersRequest,
    ): GeoTrackResponse

    /** Site Incharge's "Start Counselling" after the QR scan (no status change). */
    @POST("api/marketing/siteVisits/startCounselling")
    suspend fun startSiteVisitCounselling(
        @Header("Authorization") token: String,
        @Body body: SiteVisitIdRequest,
    ): GeoTrackResponse

    /** AI CP-outcome suggestion from the CP meeting recording (MMS-278). */
    @GET("api/marketing/clientPlaceVisits/aiSuggestion")
    suspend fun getCpAiSuggestion(
        @Header("Authorization") token: String,
        @Query("id") id: String,
    ): CpAiSuggestionResponse

    /**
     * Airix live session for the counselling recording (MMS-278): the phone
     * streams the mic to [SvLiveSessionResponse.wsUrl] so the text shows live
     * in the Airix console. `enabled = false` means record without live text.
     */
    @POST("api/marketing/siteVisits/liveSession")
    suspend fun createSiteVisitLiveSession(
        @Header("Authorization") token: String,
        @Body body: SiteVisitIdRequest,
    ): SvLiveSessionResponse

    /** Not Booking remarks "Record" (MMS-279): a short Airix live session for dictation. */
    @POST("api/marketing/siteVisits/dictationSession")
    suspend fun createSiteVisitDictationSession(
        @Header("Authorization") token: String,
        @Body body: SiteVisitIdRequest,
    ): SvLiveSessionResponse

    /** AI outcome suggestion from the counselling transcript (MMS-278). */
    @GET("api/marketing/siteVisits/aiSuggestion")
    suspend fun getSiteVisitAiSuggestion(
        @Header("Authorization") token: String,
        @Query("id") id: String,
    ): SvAiSuggestionResponse

    /** Site Incharge's red "Stop Recording"; the outcome opens after it. */
    @POST("api/marketing/siteVisits/stopCounselling")
    suspend fun stopSiteVisitCounselling(
        @Header("Authorization") token: String,
        @Body body: SiteVisitIdRequest,
    ): GeoTrackResponse

    /** Site Incharge's counselling recording (Start Counselling → Stop Recording). */
    @POST("api/marketing/siteVisits/sessionAudio")
    suspend fun saveSiteVisitSessionAudio(
        @Header("Authorization") token: String,
        @Body body: SiteVisitSessionAudioRequest,
    ): GeoTrackResponse

    /** Site Incharge assigns the follow-up CP after Booking Follow Up. */
    @POST("api/marketing/siteVisits/assignFollowUpCp")
    suspend fun assignSiteVisitFollowUpCp(
        @Header("Authorization") token: String,
        @Body body: AssignFollowUpCpRequest,
    ): AssignFollowUpCpResponse

    /** Field staff's CP meeting recording (photo → audio → OTP). */
    @POST("api/geotrack/visit/meeting-audio")
    suspend fun saveCpMeetingAudio(
        @Header("Authorization") token: String,
        @Body body: CpMeetingAudioRequest,
    ): GeoTrackResponse

    @POST("api/marketing/siteVisits/postpone")
    suspend fun postponeSiteVisit(
        @Header("Authorization") token: String,
        @Body body: PostponeSiteVisitRequest,
    ): GeoTrackResponse

    @POST("api/marketing/siteVisits/cancel")
    suspend fun cancelSiteVisit(
        @Header("Authorization") token: String,
        @Body body: CancelSiteVisitRequest,
    ): GeoTrackResponse

    @POST("api/marketing/siteVisits/convertToBooking")
    suspend fun convertSiteVisitToBooking(
        @Header("Authorization") token: String,
        @Body body: ConvertSiteVisitToBookingRequest,
    ): ConvertSiteVisitToBookingResponse

    // ── SV lifecycle transitions ────────────────────────────────────
    // Drive a siteVisits row through the same web state machine the
    // SV Overview stepper visualises. Each takes the SV's _id and
    // patches the row to the next state. assertTransition on the
    // server-side mutation enforces the legal source state — calling
    // markArrivedSite from scheduled (skipping picked_up) will 500
    // with a transition error, so the mobile flow stays linear.
    // Order: markPickedUp (at the CP) -> markArrivedSite ->
    // markPickedFromSite (return pickup) -> markDropped.

    @POST("api/marketing/siteVisits/markPickedUp")
    suspend fun markSiteVisitPickedUp(
        @Header("Authorization") token: String,
        @Body body: SiteVisitIdRequest,
    ): GeoTrackResponse

    @POST("api/marketing/siteVisits/markClientStarted")
    suspend fun markSiteVisitClientStarted(
        @Header("Authorization") token: String,
        @Body body: SiteVisitIdRequest,
    ): GeoTrackResponse

    @POST("api/marketing/siteVisits/markArrivedSite")
    suspend fun markSiteVisitArrivedSite(
        @Header("Authorization") token: String,
        @Body body: SiteVisitIdRequest,
    ): GeoTrackResponse

    @POST("api/marketing/siteVisits/markPickedFromSite")
    suspend fun markSiteVisitPickedFromSite(
        @Header("Authorization") token: String,
        @Body body: SiteVisitIdRequest,
    ): GeoTrackResponse

    @POST("api/marketing/siteVisits/markDropped")
    suspend fun markSiteVisitDropped(
        @Header("Authorization") token: String,
        @Body body: SiteVisitIdRequest,
    ): GeoTrackResponse

    // Site Visit Analysis (read-only, the web /marketing/site-visits/analysis
    // page): one day's SV counts by status, in total and per AVP. Who sees
    // what is decided by the server. date = YYYY-MM-DD; null projectId = all.
    @GET("api/marketing/siteVisits/analysis/summary")
    suspend fun getSvAnalysisSummary(
        @Header("Authorization") token: String,
        @Query("date") date: String,
        @Query("projectId") projectId: String? = null,
    ): SvAnalysisSummaryResponse

    // The SVs behind one count. bucket = pending | scheduled | enroute |
    // onsite | counselling | completed | cancelled (null = every status);
    // avpKey = an AVP's key from the summary (null = every AVP); limit 1..200.
    @GET("api/marketing/siteVisits/analysis/list")
    suspend fun getSvAnalysisList(
        @Header("Authorization") token: String,
        @Query("date") date: String,
        @Query("projectId") projectId: String? = null,
        @Query("bucket") bucket: String? = null,
        @Query("avpKey") avpKey: String? = null,
        @Query("limit") limit: Int? = null,
    ): SvAnalysisListResponse

    // Returns the enriched CP visit (lead + client + place + fieldVisit +
    // arrivalProof) used by the Completed Visit Detail screen. Mirrors the
    // web's clientPlaceVisits.get() Convex query.
    @GET("api/marketing/clientPlaceVisits/get")
    suspend fun getCpVisitDetail(
        @Header("Authorization") token: String,
        @Query("id") id: String
    ): CpVisitDetailResponse

    @GET("api/marketing/clientPlaceVisits/joint-workflow")
    suspend fun getJointCpWorkflow(
        @Header("Authorization") token: String,
        @Query("id") id: String,
    ): JointCpWorkflowResponse

    @GET("api/marketing/clientPlaceVisits/completed-count")
    suspend fun getCompletedCpCount(
        @Header("Authorization") token: String,
        @Query("date") date: String,
        @Query("staffId") staffId: String? = null,
    ): CpCompletedCountResponse

    @POST("api/marketing/clientPlaceVisits/joint-arrival-preflight")
    suspend fun preflightJointCpArrival(
        @Header("Authorization") token: String,
        @Body body: JointCpLocationRequest,
    ): JointCpWorkflowResponse

    /** Higher-level participant's no-OTP arrival/proximity confirmation. */
    @POST("api/marketing/clientPlaceVisits/joint-participant-ready")
    suspend fun markJointCpParticipantReady(
        @Header("Authorization") token: String,
        @Body body: JointCpLocationRequest,
    ): JointCpWorkflowResponse

    @POST("api/marketing/clientPlaceVisits/joint-submit-review")
    suspend fun submitJointCpReview(
        @Header("Authorization") token: String,
        @Header("Idempotency-Key") requestId: String,
        @Body body: JointCpSubmitReviewRequest,
    ): JointCpWorkflowResponse

    @POST("api/marketing/clientPlaceVisits/joint-complete-review")
    suspend fun completeJointCpReview(
        @Header("Authorization") token: String,
        @Header("Idempotency-Key") requestId: String,
        @Body body: JointCpCompleteReviewRequest,
    ): JointCpWorkflowResponse

    // Marketing CP visits assigned to the bearer or their immediate reports.
    // Used by Home's "Today's Trip" merge so visits that exist in
    // `clientPlaceVisits` but have no companion fieldVisits row yet
    // still surface on the home screen.
    @GET("api/marketing/clientPlaceVisits/my")
    suspend fun getMyMarketingCpVisits(
        @Header("Authorization") token: String,
        @Query("fromDate") fromDate: String? = null,
        @Query("toDate") toDate: String? = null,
        // CP list screen sends mine or direct explicitly. Keep the historical
        // default for Home and create-reconciliation callers until their
        // separate behavior is migrated intentionally.
        @Query("scope") scope: String = "all",
        // Browsable list screens pass a high limit so client-side search can
        // reach a specific client; Home/today merges leave it null (default).
        @Query("limit") limit: Int? = null,
        // Server-side full-text search — reaches visits beyond the recency cap
        // (e.g. a super-admin searching for an older client).
        @Query("search") search: String? = null,
        @Query("assignedStaffId") assignedStaffId: String? = null,
        @Query("telecallerStaffId") telecallerStaffId: String? = null,
        @Query("status") status: String? = null,
        @Query("outcome") outcome: String? = null,
        @Query("cpType") cpType: String? = null,
        @Query("cursor") cursor: String? = null,
        @Query("pageSize") pageSize: Int? = null,
    ): MyMarketingCpVisitsResponse

    @GET("api/marketing/clientPlaceVisits/filter-options")
    suspend fun getMarketingCpVisitFilterOptions(
        @Header("Authorization") token: String,
        @Query("scope") scope: String,
        @Query("fromDate") fromDate: String? = null,
        @Query("toDate") toDate: String? = null,
    ): CpVisitFilterOptionsResponse

    @GET("api/sitevisits/filter-options")
    suspend fun getSiteVisitFilterOptions(
        @Header("Authorization") token: String,
        @Query("fromDate") fromDate: String? = null,
        @Query("toDate") toDate: String? = null,
    ): SiteVisitFilterOptionsResponse

    // ── Timeline (self-view) ──

    @GET
    suspend fun getTimeline(
        @Header("Authorization") token: String,
        @Url url: String = DIRECT_TIMELINE_URL,
        @Query("staffId") staffId: String? = null,
        @Query("dayStart") dayStart: Long,
        @Query("dayEnd") dayEnd: Long,
    ): TimelineResponse

    @GET
    suspend fun getSessionRoute(
        @Header("Authorization") token: String,
        @Url url: String = DIRECT_SESSION_ROUTE_URL,
        @Query("staffId") staffId: String? = null,
        @Query("dayStart") dayStart: Long,
        @Query("dayEnd") dayEnd: Long,
        @Query("minStopMinutes") minStopMinutes: Int? = null,
    ): SessionRouteResponse

    /** The day's route matched to roads (geo service roadsnap). */
    @GET
    suspend fun getSnappedRoute(
        @Header("Authorization") token: String,
        @Url url: String = DIRECT_SNAPPED_ROUTE_URL,
        @Query("staffId") staffId: String? = null,
        @Query("date") date: String,
    ): SnappedRouteResponse

    @GET
    suspend fun getTrips(
        @Header("Authorization") token: String,
        @Url url: String = DIRECT_TRIPS_URL,
        @Query("staffId") staffId: String? = null,
        @Query("from") startDate: Long,
        @Query("to") endDate: Long,
    ): TripsResponse

    companion object {
        const val DIRECT_BASE_URL = "https://api-geo.theairix.com"
        const val DIRECT_LOCATION_BATCH_URL = "$DIRECT_BASE_URL/api/tracking/location/batch"
        const val DIRECT_HEARTBEAT_URL = "$DIRECT_BASE_URL/api/tracking/heartbeat"
        const val DIRECT_TAMPER_URL = "$DIRECT_BASE_URL/api/tracking/tamper-events"
        const val DIRECT_START_URL = "$DIRECT_BASE_URL/api/tracking/sessions/start"
        const val DIRECT_CURRENT_SESSION_URL = "$DIRECT_BASE_URL/api/tracking/sessions/current"
        const val DIRECT_STOP_URL = "$DIRECT_BASE_URL/api/tracking/sessions/end"
        const val DIRECT_LIVE_URL = "$DIRECT_BASE_URL/api/tracking/live"
        const val DIRECT_DAY_STATUS_URL = "$DIRECT_BASE_URL/api/geotrack/day-status"
        const val DIRECT_TIMELINE_URL = "$DIRECT_BASE_URL/api/geotrack/timeline"
        const val DIRECT_TRIPS_URL = "$DIRECT_BASE_URL/api/tracking/trips"
        const val DIRECT_NEARBY_STAFF_URL = "$DIRECT_BASE_URL/api/geotrack/nearby-staff"
        const val DIRECT_SESSION_ROUTE_URL = "$DIRECT_BASE_URL/api/geotrack/session-route"
        const val DIRECT_SNAPPED_ROUTE_URL = "$DIRECT_BASE_URL/api/geotrack/snapped-route"
        const val DIRECT_PLACE_SEARCH_URL = "$DIRECT_BASE_URL/api/tracking/places/search"
        const val DIRECT_ROUTE_URL = "$DIRECT_BASE_URL/api/geotrack/route"
        const val DIRECT_GEOCODE_URL = "$DIRECT_BASE_URL/api/geotrack/geocode-address"

        // Single shared client (see ApiService.create() — same rationale):
        // build once, reuse the connection pool across every trip/visit call
        // instead of rebuilding an OkHttpClient per call site.
        private val instance: GeoTrackApi by lazy { buildService() }

        fun create(): GeoTrackApi = instance

        private fun buildService(): GeoTrackApi {
            val logging = HttpLoggingInterceptor().apply {
                level = if (BuildConfig.DEBUG) HttpLoggingInterceptor.Level.BODY
                else HttpLoggingInterceptor.Level.NONE
            }
            // MMS business endpoints can invalidate the MMS session. Direct
            // GeoTrack transport is a separate authority: its failures must
            // retry/fail without clearing an otherwise valid app login.
            val authWatchdog = okhttp3.Interceptor { chain ->
                val request = chain.request()
                val response = chain.proceed(request)
                if (com.manjugroups.m_connect.auth.SessionInvalidationPolicy.shouldInvalidate(
                        responseCode = response.code,
                        authorizationHeader = request.header("Authorization"),
                        requestHost = request.url.host,
                        sessionAuthorityHost = java.net.URI(BuildConfig.BASE_URL).host.orEmpty(),
                        requestPath = request.url.encodedPath,
                        responseBody = if (response.code == 401) {
                            runCatching { response.peekBody(64 * 1024).string() }.getOrNull()
                        } else {
                            null
                        },
                    )
                ) {
                    com.manjugroups.m_connect.auth.SessionInvalidationBus
                        .reportUnauthorized(request.header("Authorization"))
                }
                response
            }
            val completionTimeout = okhttp3.Interceptor { chain ->
                val path = chain.request().url.encodedPath
                if (path in SLOW_OPERATION_PATHS) {
                    // These mutations can finish their database work after a
                    // normal 30-second response window. Do not report a network
                    // failure after the server has already committed the CP/SV.
                    chain.withReadTimeout(90, TimeUnit.SECONDS).proceed(chain.request())
                } else {
                    chain.proceed(chain.request())
                }
            }
            val client = OkHttpClient.Builder()
                // Offline support — see OfflineHttpCache: GETs are stored and
                // replayed when the device has no network, so screens keep
                // their data. Online behaviour is unchanged.
                .apply { OfflineHttpCache.cache()?.let { cache(it) } }
                .addInterceptor(OfflineHttpCache.serveStaleWhenOffline)
                .addNetworkInterceptor(OfflineHttpCache.storeResponses)
                .addInterceptor(AppBuildHeaders.interceptor)
                .addInterceptor(completionTimeout)
                .addInterceptor(IssueReporter.httpInterceptor)
                .addInterceptor(ApiErrors.interceptor)
                .addInterceptor(authWatchdog)
                .addInterceptor(logging)
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            return Retrofit.Builder()
                .baseUrl(BuildConfig.BASE_URL)
                .client(client)
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(GeoTrackApi::class.java)
        }

        private val SLOW_OPERATION_PATHS = setOf(
            "/api/marketing/clientPlaceVisits/create",
            "/api/geotrack/visit/start",
            "/api/geotrack/visit/arrival-otp/request",
            "/api/geotrack/visit/arrival-otp/verify",
            "/api/marketing/clientPlaceVisits/markClientMet",
            "/api/geotrack/visit/complete",
            "/api/marketing/clientPlaceVisits/setOutcome",
            "/api/marketing/clientPlaceVisits/joint-workflow",
            "/api/marketing/clientPlaceVisits/joint-arrival-preflight",
            "/api/marketing/clientPlaceVisits/joint-participant-ready",
            "/api/marketing/clientPlaceVisits/joint-submit-review",
            "/api/marketing/clientPlaceVisits/joint-complete-review",
        )

    }
}

// ── Request Models ──

data class LocationPoint(
    val pointId: String,
    val deviceSequence: Long,
    val lat: Double,
    val lng: Double,
    val accuracy: Float,
    val speed: Float,
    val bearing: Float,
    val altitude: Double? = null,
    val activity: String,
    val activityConfidence: Int,
    val isMock: Boolean,
    val batteryPct: Int,
    val networkType: String,
    val gpsEnabled: Boolean,
    val airplaneMode: Boolean,
    val recordedAt: Long,
    // Trip attribution, stamped when the point was captured. Additive: a
    // deployment that does not read these ignores them, and a point buffered by
    // an older build sends them as null.
    val contextType: String? = null,
    val contextId: String? = null,
)

data class PushBatchRequest(
    val sessionId: String? = null,
    val deviceId: String? = null,
    val requestId: String,
    val points: List<LocationPoint>
)

data class HeartbeatRequest(
    val sessionId: String? = null,
    val deviceId: String? = null,
    val requestId: String,
    val deviceSequence: Long,
    val batteryPct: Int,
    val appVersion: String,
    // Client tick time (ms epoch). The server stores this as the heartbeat
    // timestamp so offline-queued heartbeats backfill the web battery/uptime
    // history at their ORIGINAL time instead of the replay time.
    val recordedAt: Long? = null,
    // Device state at this tick. Lets the server attribute a gap ACCURATELY:
    // a missed-heartbeat window whose surrounding (buffered) heartbeats show
    // airplaneMode=true / locationEnabled=false is FLIGHT MODE / LOCATION OFF
    // tampering — not just a no-signal dead zone.
    val airplaneMode: Boolean? = null,
    val locationEnabled: Boolean? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    val networkAvailable: Boolean? = null,
    val permissionState: String? = null,
    val movementMode: String? = null,
    val trackingActive: Boolean? = null,
    val backgroundRestricted: Boolean? = null,
    // The trip running at this tick. A heartbeat is always sent live, so unlike
    // a location point this is read at send time — and it is what tells the
    // backend a trip is still open when the point stream has gone quiet.
    val contextType: String? = null,
    val contextId: String? = null,
)

data class TamperReportRequest(
    // Fallback identity when the bearer token no longer resolves on the geo
    // service and no session id is known (400 "staffId and eventType are
    // required"). A valid token still wins server-side.
    val staffId: String? = null,
    val sessionId: String? = null,
    val eventType: String,
    val metadata: Map<String, Any?> = emptyMap(),
    // Original occurrence time (ms epoch) for offline-queued events, so a
    // replayed GPS_DISABLED/REBOOT surfaces in the feed when it HAPPENED.
    val detectedAt: Long? = null,
    val requestId: String,
)

data class DirectTrackingStartRequest(
    val deviceId: String,
    val contextType: String = "attendance",
    val contextId: String? = null,
    val source: String = "mconnect",
    val trigger: String = "attendance_punch_in",
    val startedAt: Long,
    val lat: Double? = null,
    val lng: Double? = null,
    val batteryPct: Int? = null,
)

data class DirectTrackingStopRequest(
    val sessionId: String,
    val endedAt: Long,
    val lat: Double? = null,
    val lng: Double? = null,
    val reason: String = "attendance_punch_out",
)

data class DirectTrackingSessionResponse(
    val success: Boolean,
    val data: DirectTrackingSessionData? = null,
    val error: String? = null,
)

data class DirectTrackingSessionData(
    val sessionId: String,
    val staffId: String? = null,
    val policyKey: String? = null,
    val contextType: String? = null,
    val state: String? = null,
    val deviceId: String? = null,
    val startedAt: String? = null,
    val lastLat: Double? = null,
    val lastLng: Double? = null,
    val batteryPct: Int? = null,
    val trackingLive: Boolean = false,
    val endedAt: String? = null,
)

// ── Response Models ──

data class GeoTrackResponse(
    val success: Boolean,
    val error: String? = null,
    val status: String? = null,
    // Enriched CP completion responses expose the authoritative parent state.
    // Keep legacy aliases because older deployments only returned `status`.
    val effectiveStatus: String? = null,
    // CP setOutcome returns the updated parent row inside `visit`. Keep the
    // top-level aliases too because older deployments returned them directly.
    // Outcome callers must validate this state before closing the field trip.
    val outcome: String? = null,
    val cpVisitStatus: String? = null,
    val visit: CpVisitDetail? = null,
    val clientPlaceVisitId: String? = null,
    val fieldVisitId: String? = null,
    val fieldVisit: CpVisitFieldVisit? = null,
    val completionProof: JsonElement? = null,
    val alreadyCompleted: Boolean? = null,
    val siteVisitId: String? = null,
    val confirmationStatus: String? = null,
    val alreadyCancelled: Boolean? = null,
    val followUpTaskId: String? = null,
    val assignedToStaffId: String? = null,
    val dueAt: Long? = null,
    val alreadyProcessed: Boolean? = null,
    val revisit: CpRevisitInfo? = null,
    val inserted: Int? = null,
    val insertedCount: Int? = null,
    val duplicateCount: Int? = null,
    val filteredCount: Int? = null,
    val filteredReasons: Map<String, Int>? = null,
    val tamperDetected: Boolean? = null,
    // Server-side rejection diagnostics for a batch: how many points were
    // dropped by the accuracy gate vs the clock-in→clock-out window clamp.
    // Makes a "Live but zero GPS stored" day attributable from logcat.
    val rejectedAccuracy: Int? = null,
    val rejectedWindow: Int? = null,
)

data class CpRevisitInfo(
    val creationStatus: String,
    val reason: String,
    val scheduledDate: String,
    val scheduledTime: String? = null,
    val visitId: String? = null,
    val error: String? = null,
)

data class TrackingSession(
    // The Go tracking service names these `sessionId` / `state`; the original
    // backend used `_id` / `sessionState`. Accept either.
    @com.google.gson.annotations.SerializedName(value = "_id", alternate = ["sessionId", "id"])
    val id: String? = null,
    val staffId: String,
    val policyKey: String? = null,
    val contextType: String? = null,
    val contextId: String? = null,
    @com.google.gson.annotations.SerializedName(value = "sessionState", alternate = ["state"])
    val sessionState: String? = null,
    val deviceId: String? = null,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val startedAt: Long = 0L,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val endedAt: Long? = null,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val lastHeartbeatAt: Long? = null,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val lastLocationAt: Long? = null,
    val routeExpectedDistanceMeters: Int? = null,
    val routeActualDistanceMeters: Int? = null,
    val routeVarianceMeters: Int? = null
)

data class PlaceSearchResponse(
    val success: Boolean,
    val data: List<PlaceSuggestion> = emptyList(),
    val error: String? = null
)

data class PlaceSuggestion(
    val id: String,
    val name: String,
    val address: String? = null,
    val lat: Double? = null,
    val lng: Double? = null
)

data class TimelineResponse(
    val success: Boolean,
    val data: List<TimelinePoint>? = null
)

data class SessionRouteResponse(
    val success: Boolean,
    val data: SessionRouteData? = null,
    val error: String? = null
)

data class SessionRouteData(
    val session: TrackingSession? = null,
    val timeline: List<TimelinePoint> = emptyList(),
    val trips: List<GeoTrip> = emptyList(),
    val stops: List<GeoTripStop> = emptyList(),
    val routeStart: Long = 0L,
    val routeEnd: Long = 0L,
    val distanceMeters: Int = 0
)

data class LiveStatusResponse(
    val success: Boolean,
    val data: List<GeoLiveStatus>? = null,
    val error: String? = null
)

data class GeoLiveStatus(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val staffId: String,
    val staffName: String? = null,
    val staffPhoto: String? = null,
    val designation: String? = null,
    val department: String? = null,
    val lat: Double = 0.0,
    val lng: Double = 0.0,
    val speed: Double = 0.0,
    val bearing: Double = 0.0,
    val activity: String? = null,
    val batteryPct: Int = 0,
    val isOnline: Boolean = false,
    val lastSeen: Long = 0L,
    val hasTamperAlert: Boolean = false,
    val movementMode: String? = null,
    val trackingActive: Boolean = false
)

data class TimelinePoint(
    val lat: Double,
    val lng: Double,
    val speed: Double,
    val activity: String,
    val movementMode: String? = null,
    // Optional: older payloads omit them (nullable so Gson never fails the list).
    val accuracy: Double? = null,
    val isMock: Boolean? = null,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val recordedAt: Long,
)

// ── Visit / Trip Models ──

data class CreateVisitRequest(
    val clientPlaceId: String,
    val scheduledDate: String,
    val notes: String? = null
)

data class CreateVisitResponse(
    val success: Boolean,
    val visitId: String? = null,
    val error: String? = null
)

data class StartVisitRequest(
    val visitId: String,
    val lat: Double? = null,
    val lng: Double? = null
)

data class CompleteVisitRequest(
    val visitId: String,
    val lat: Double? = null,
    val lng: Double? = null,
    val remarks: String? = null,
    val arrivalPhotoStorageId: String? = null,
    val clientMet: Boolean? = null,
    val outcome: String? = null,
    val cpOutcomeNotes: String? = null,
    val postponeReasons: List<String>? = null,
    val followUpDate: String? = null,
    val followUpTime: String? = null,
)

data class RouteRequest(
    val originLat: Double,
    val originLng: Double,
    val destLat: Double,
    val destLng: Double
)

data class RouteResponse(
    val success: Boolean,
    val encodedPolyline: String? = null,
    val distanceMeters: Double? = null,
    val durationSeconds: Double? = null,
    val error: String? = null
)

data class GeocodeAddressRequest(
    val address: String
)

data class GeocodeAddressResponse(
    val success: Boolean,
    val lat: Double? = null,
    val lng: Double? = null,
    val formattedAddress: String? = null,
    val placeId: String? = null,
    val name: String? = null,
    val error: String? = null
)

data class ArrivalOtpRequestBody(
    val visitId: String,
    val lat: Double,
    val lng: Double
)

data class ArrivalOtpRequestResponse(
    val success: Boolean,
    val error: String? = null,
    val contactPhoneMasked: String? = null,
    val distance: Int? = null,
    val radius: Int? = null
)

data class ArrivalOtpVerifyBody(
    val visitId: String,
    val otp: String,
    val lat: Double? = null,
    val lng: Double? = null,
    // Storage id of the arrival photo we just uploaded. Sending it
    // along with OTP verify links the photo to the fieldVisit row
    // immediately, instead of having to wait for completeVisit to
    // fire at trip-end. The web admin CP visit detail page was
    // showing "No arrival photo yet" for that whole window — this
    // closes the gap.
    val arrivalPhotoStorageId: String? = null,
)

data class ArrivalOtpVerifyResponse(
    val success: Boolean,
    val error: String? = null,
    val attemptsRemaining: Int? = null,
    val arrivalDistanceFromPlaceMeters: Int? = null
)

data class ArrivalOtpCancelBody(val visitId: String)

// KOS-37: marketing CP-visit mutations exposed over HTTP for the mobile client.
data class MarkClientMetRequest(
    val id: String,
    val clientMet: Boolean,
    val clientNoShowReason: String? = null
)

data class CancelCpVisitRequest(
    val id: String,
    val reason: String? = null
)

data class CreateCpVisitRequest(
    val leadId: String? = null,
    val clientName: String? = null,
    val mobileNumber: String,
    val assignedStaffId: String,
    // Explicit LMO / Channel Partner / BDO owner (parity with the web CP form).
    // The backend validates eligibility and falls back to the lead owner /
    // creator when omitted.
    val lmoStaffId: String? = null,
    val scheduledDate: String,
    val scheduledTime: String? = null,
    val visitAddress: String,
    val visitLat: Double? = null,
    val visitLng: Double? = null,
    val googleMapsLink: String? = null,
    val notes: String? = null,
    val projectId: String? = null,
    // CP Type is mandatory: an untyped row cannot be routed or labelled
    // correctly by either mobile completion or the web CP list.
    val cpType: String,
    val jointCpCategory: String? = null,
    // New Client CP only. The server derives Own Referral's staff identity
    // from the first authenticated attendance; mobile never sends a staff id.
    val referralSourceType: String? = null,
    val referringClientId: String? = null,
    // Explicit 6-digit pincode. The compiled visitAddress already carries it
    // as a "Pincode: NNNNNN" segment, but sending it separately means the
    // server stores it as a real column instead of re-parsing free text.
    val pincode: String? = null,
    // Joint CP only: the SECOND participant. Ignored server-side for every
    // other cpType.
    val jointStaffIds: List<String>? = null,
)

data class OutOfStationHandoffRequest(
    val clientName: String,
    val mobileNumber: String,
    val projectId: String,
    val scheduledDate: String,
    val scheduledTime: String? = null,
    // Owner of the visit, as on a CP.
    val lmoStaffId: String? = null,
    // Proposed site incharge; the GM can change it before confirming.
    val assignedStaffId: String? = null,
    val visitAddress: String? = null,
    val visitLat: Double? = null,
    val visitLng: Double? = null,
    val googleMapsLink: String? = null,
    val notes: String? = null,
    // SV details the GM's approval puts on the site visit (server requires
    // a named visitor, travel mode, and a cab pickup time).
    val attendees: List<SiteVisitAttendeeRequest>? = null,
    val expectedAttendeeCount: Int? = null,
    val travelMode: String? = null,
    val pickupTime: String? = null,
)

data class OutOfStationHandoffResponse(
    val success: Boolean,
    val handoffId: String? = null,
    val error: String? = null,
)

data class CreateCpVisitResponse(
    val success: Boolean,
    @com.google.gson.annotations.SerializedName(value = "id", alternate = ["visitId"])
    val id: String? = null,
    val requestId: String? = null,
    val alreadyCreated: Boolean? = null,
    val fieldVisitId: String? = null,
    val followupId: String? = null,
    val clientPlaceId: String? = null,
    val clientId: String? = null,
    val cpType: String? = null,
    val jointCpCategory: String? = null,
    val error: String? = null,
)

data class CreateSiteVisitRequest(
    val requestId: String,
    val routing: String,
    val origin: String,
    val leadId: String? = null,
    val clientName: String? = null,
    val mobileNumber: String,
    val projectId: String,
    val scheduledDate: String,
    val scheduledTime: String,
    val pickupTime: String? = null,
    val travelMode: String,
    val telecallerId: String,
    val bdoStaffId: String,
    val inchargeStaffId: String,
    val fieldStaffId: String? = null,
    val hodStaffId: String,
    val avpStaffId: String,
    val gmStaffId: String,
    val seniorManagerStaffId: String,
    val pickupAddress: String,
    val pickupLat: Double,
    val pickupLng: Double,
    val pickupGoogleMapsLink: String? = null,
    val expectedAttendeeCount: Int? = null,
    val attendees: List<SiteVisitAttendeeRequest>? = null,
    val notes: String? = null,
    val coreLeadId: String? = null,
)

data class CreateSiteVisitResponse(
    val success: Boolean,
    val siteVisitId: String? = null,
    val handoffId: String? = null,
    val clientPlaceVisitId: String? = null,
    val mode: String? = null,
    val message: String? = null,
    val error: String? = null,
    val code: String? = null,
)

data class RecordCpReferralRequest(
    val id: String,
    val clientName: String,
    val mobileNumber: String,
    val address: String,
)

data class SetOutcomeRequest(
    val id: String,
    val outcome: String,
    val postponeReasons: List<String>? = null,
    val notes: String? = null,
    // Gift-distribution handover photo (captured post-OTP). The backend attaches
    // it to the field visit before the completion-proof check so the outcome
    // doesn't fail on a photo that completeVisit links a moment later.
    val arrivalPhotoStorageId: String? = null,
    // Collection-CP follow-up slot: when the staff picks a date/time to return
    // and collect (nothing collected, or a partial with a balance still due),
    // the backend spawns the next collection_cp for this date/time.
    val followUpDate: String? = null,
    val followUpTime: String? = null,
    // Required to attribute a Joint CP outcome to the authenticated lower-level
    // participant. Harmless for ordinary CPs and ignored by older servers.
    val actingStaffId: String? = null,
)

// ── Out-of-geofence CP completion GM approval ──
data class CpApprovalActionRequest(val id: String)
data class CpApprovalRejectRequest(val id: String, val remark: String)
/**
 * The out-of-geofence reason, plus where the phone was when it was given so the
 * web CP flow shows "More than 300 m: YES" and the reason immediately. The
 * position fields are optional (Gson drops nulls) and an older backend simply
 * ignores them.
 */
data class CpGeofenceRemarkRequest(
    val id: String,
    val remark: String,
    val lat: Double? = null,
    val lng: Double? = null,
    val distanceMeters: Double? = null,
)

data class CpApprovalsResponse(
    val success: Boolean = false,
    val error: String? = null,
    val items: List<CpApprovalItem> = emptyList(),
)

data class CpApprovalItem(
    val id: String,
    // Why it waits: "out_of_geofence", or "client_not_met_sv" (client not met
    // on a Same Area SV's CP: the GM confirms the SV or sends the CP back).
    val reason: String? = null,
    val svScheduledDate: String? = null,
    val svScheduledTime: String? = null,
    val outcome: String? = null,
    val notes: String? = null,
    val cpType: String? = null,
    val clientName: String? = null,
    val staffName: String? = null,
    val staffId: String? = null,
    // The GM this completion waits on; only they can approve/reject.
    // Older backends omit these (canDecide null = unknown, buttons shown).
    val gmStaffId: String? = null,
    val gmName: String? = null,
    val canDecide: Boolean? = null,
    val placeName: String? = null,
    val placeAddress: String? = null,
    val distanceMeters: Double? = null,
    val travelledDistanceMeters: Double? = null,
    val completionLat: Double? = null,
    val completionLng: Double? = null,
    val staffRemark: String? = null,
    val photoUrl: String? = null,
    val requestedAt: Double? = null,
    val scheduledDate: String? = null,
    val scheduledTime: String? = null,
    val startedAt: Double? = null,
    val completedAt: Double? = null,
    val arrivalVerifiedAt: Double? = null,
    val startLat: Double? = null,
    val startLng: Double? = null,
    val endLat: Double? = null,
    val endLng: Double? = null,
    val arrivalLat: Double? = null,
    val arrivalLng: Double? = null,
    val placeLat: Double? = null,
    val placeLng: Double? = null,
) {
    /** Client not met on a Same Area SV's CP: approve = Confirm SV, reject = Send back. */
    val isClientNotMetSv: Boolean get() = reason == "client_not_met_sv"
}

data class CpApprovalRouteResponse(
    val success: Boolean = false,
    val error: String? = null,
    val data: CpApprovalRouteData? = null,
)

data class CpApprovalRouteData(
    val id: String,
    // Whose GPS to read from the geo service when Convex has no points.
    val staffId: String? = null,
    val startedAt: Double? = null,
    val endedAt: Double? = null,
    val startLat: Double? = null,
    val startLng: Double? = null,
    val endLat: Double? = null,
    val endLng: Double? = null,
    val routePoints: List<CpApprovalRoutePoint>? = emptyList(),
    val routeSource: String? = null,
)

data class CpApprovalRoutePoint(
    val lat: Double,
    val lng: Double,
    val recordedAt: Double,
)

// ── CP trip map: involved staff tracks (read-only) ──
// Every field nullable / Double for timestamps: one unexpected value must not
// fail the whole parse (see the Gson parse traps note in the repo memory).

data class CpStaffTracksResponse(
    val success: Boolean = false,
    val data: CpStaffTracksData? = null,
    val error: String? = null,
)

data class CpStaffTracksData(
    val visitId: String? = null,
    val cpType: String? = null,
    val staff: List<CpStaffTrackDto>? = null,
)

data class CpStaffTrackDto(
    val staffId: String? = null,
    val staffName: String? = null,
    val isPrimary: Boolean? = null,
    val workflowRole: String? = null,
    val routeColor: String? = null,
    val startedAt: Double? = null,
    val completedAt: Double? = null,
    val windowStart: Double? = null,
    val windowEnd: Double? = null,
    val tripOpen: Boolean? = null,
    val routeAvailable: Boolean? = null,
    val routePoints: List<CpApprovalRoutePoint>? = null,
    val distanceMeters: Double? = null,
    val recordedDistanceMeters: Double? = null,
    val live: CpStaffLiveFixDto? = null,
)

data class CpStaffLiveFixDto(
    val lat: Double? = null,
    val lng: Double? = null,
    val lastSeen: Double? = null,
    val trackingActive: Boolean? = null,
    // Motion hints for the "Moving / Walking / Idle" status (optional).
    val movementMode: String? = null,
    val activity: String? = null,
    val speed: Double? = null,
)

data class CpLiveStatusResponse(
    val success: Boolean = false,
    val data: List<CpLiveStatusRow>? = null,
    val error: String? = null,
)

data class CpLiveStatusRow(
    val staffId: String? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val lastSeen: Long? = null,
    val trackingActive: Boolean? = null,
    // Geo-derived movement class (stationary / walking / two_wheeler /
    // vehicle / anomaly), the phone's activity-recognition label, and m/s.
    val movementMode: String? = null,
    val activity: String? = null,
    val speed: Double? = null,
)

data class ConvertCpVisitToSiteVisitRequest(
    val id: String,
    val projectId: String,
    val scheduledDate: String,
    val scheduledTime: String? = null,
    val telecallerId: String? = null,
    val convertedByStaffId: String? = null,
    val assignedTelecallerStaffId: String? = null,
    val inchargeStaffId: String? = null,
    val hodStaffId: String? = null,
    val avpStaffId: String? = null,
    val gmStaffId: String? = null,
    val seniorManagerStaffId: String? = null,
    val expectedAttendeeCount: Int? = null,
    val attendees: List<SiteVisitAttendeeRequest>? = null,
    val pickupAddress: String? = null,
    val pickupLat: Double? = null,
    val pickupLng: Double? = null,
    val pickupGoogleMapsLink: String? = null,
    val pickupTime: String? = null,
    val travelMode: String? = null,
    val vehiclePreference: String? = null,
    val foodPreferences: String? = null,
    val notes: String? = null,
)

data class SiteVisitAttendeeRequest(
    val name: String? = null,
    val relation: String? = null,
    val age: String? = null,
    val isVeg: Boolean? = null
)

data class ConvertCpVisitToSiteVisitResponse(
    val success: Boolean,
    val siteVisitId: String? = null,
    val visitId: String? = null,
    val error: String? = null,
)

// ── Address service ─────────────────────────────────────────────
// Wire-level shape for the 7-field address-parser endpoint, the
// Places-Autocomplete proxy, and the Places-Details / reverse-Geocode
// resolver. See convex/http.ts for the matching server side.

data class AddressParseRequest(val raw: String)

data class AddressParseFields(
    val doorNo: String? = null,
    val street: String? = null,
    val addressLine1: String? = null,
    val addressLine2: String? = null,
    val city: String? = null,
    val state: String? = null,
    val pincode: String? = null,
)

data class AddressParseResponse(
    val success: Boolean = false,
    val fields: AddressParseFields? = null,
    val error: String? = null,
)

data class AddressAutocompleteSuggestion(
    val placeId: String,
    val description: String,
    val mainText: String,
    val secondaryText: String? = null,
)

data class AddressAutocompleteResponse(
    val success: Boolean = false,
    val suggestions: List<AddressAutocompleteSuggestion> = emptyList(),
    val error: String? = null,
)

data class AddressPlaceComponents(
    val doorNo: String? = null,
    val street: String? = null,
    val addressLine1: String? = null,
    val addressLine2: String? = null,
    val city: String? = null,
    val state: String? = null,
    val pincode: String? = null,
)

data class AddressPlaceResponse(
    val success: Boolean = false,
    val lat: Double? = null,
    val lng: Double? = null,
    val formattedAddress: String? = null,
    val googleMapsLink: String? = null,
    val components: AddressPlaceComponents? = null,
    val error: String? = null,
)

// Collection CP — post-sales booking lookup + collection submit.
// Returned by /api/postsales/cases/byMobile. One row per confirmed
// booking the client has. balanceAmount drives the Payment Entry
// sheet's "Balance ₹X" caption on each option, totalAmount/
// approvedCollectedAmount let mobile pick a milestone label
// without re-asking the user.
data class PostSaleCaseSummary(
    @com.google.gson.annotations.SerializedName("_id") val id: String,
    val bookingId: String? = null,
    val bookingRefNo: String,
    val clientName: String,
    val mobileNumber: String,
    val projectName: String? = null,
    val plotNo: String? = null,
    val totalAmount: Double = 0.0,
    val approvedCollectedAmount: Double = 0.0,
    val pendingCollectedAmount: Double = 0.0,
    val balanceAmount: Double = 0.0,
    val tenPercentAmount: Double = 0.0,
    val currentStage: String? = null,
) : java.io.Serializable

data class PostSaleCasesByMobileResponse(
    val success: Boolean = false,
    val cases: List<PostSaleCaseSummary> = emptyList(),
    val error: String? = null,
)

/** POST /api/postsales/collections/submit — Payment Entry submission
 *  from the in-trip Collection CP flow. `collectedByName` /
 *  `collectedByStaffId` come from the authenticated session on the
 *  server, so we only send the form fields. `proofStorageId` is the
 *  id returned by /api/storage/upload after the user attaches a
 *  proof file. `paymentMode` mirrors the web union (cash/upi/neft/
 *  rtgs/cheque/dd/bank). */
data class SubmitCollectionRequest(
    val cpVisitId: String? = null,
    val caseId: String,
    val amount: Double,
    val paymentMode: String,
    val transactionReference: String? = null,
    val bankName: String? = null,
    val branchName: String? = null,
    val paymentInstrumentDate: String? = null,
    val proofStorageId: String? = null,
    val proofFileName: String? = null,
    val notes: String? = null,
)

data class SubmitCollectionResponse(
    val success: Boolean = false,
    val collectionId: String? = null,
    val collectionRefNo: String? = null,
    val alreadySubmitted: Boolean = false,
    val error: String? = null,
)

/**
 * One customerCollections row enriched with the case/booking caption
 * strings the two Library screens need. The "my" feed and the
 * "for-accounts" feed both return this shape — only `receipt` is
 * accounts-only and stays null on the executive's list.
 *
 * `customerPaymentCategory` is what the executive's UI uses to bucket
 * a row as SELF_FINANCE (`cash_in_hand`) vs BANK_LOAN (`loan`). It
 * comes from the booking's payment category, not from any field on
 * the collection itself, so it can be null if the underlying case is
 * deleted.
 */
data class CustomerCollectionRow(
    @com.google.gson.annotations.SerializedName("_id") val id: String,
    val collectionRefNo: String,
    val caseId: String,
    val bookingId: String,
    val amount: Double = 0.0,
    val collectionDate: String? = null,
    val paymentMode: String,
    val transactionReference: String? = null,
    val bankName: String? = null,
    val notes: String? = null,
    val collectedByName: String? = null,
    val collectedByStaffId: String? = null,
    val proofStorageId: String? = null,
    val proofFileName: String? = null,
    val verificationStatus: String,
    val verificationNotes: String? = null,
    val verifiedByName: String? = null,
    val verifiedAt: String? = null,
    val collectorEditedAt: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val customerName: String? = null,
    val bookingRefNo: String? = null,
    val projectName: String? = null,
    val plotNo: String? = null,
    val customerPaymentCategory: String? = null,
)

data class CustomerCollectionsListResponse(
    val success: Boolean = false,
    val collections: List<CustomerCollectionRow> = emptyList(),
    val error: String? = null,
    // Scroll pagination. Both are absent on endpoints/backends that don't
    // paginate, which reads as "this was the whole list" — the pre-pagination
    // behavior.
    val nextCursor: Double? = null,
    val hasMore: Boolean = false,
)

/** Accountant taps Approve. `notes` is optional remarks attached to
 *  the approval — most flows leave it empty. */
data class ApproveCollectionRequest(
    val collectionId: String,
    val notes: String? = null,
    // Required by the server (web parity): "with_receipt" | "without_receipt",
    // and the receipt number when a receipt exists. Without them every
    // approve answered HTTP 400.
    val receiptMode: String? = null,
    val receiptNo: String? = null,
)

/** Accountant taps Reject. `remarks` is required — server returns 400
 *  if missing. Drives the rejected-row's "Rectify" prefill on the
 *  executive's side. */
data class RejectCollectionRequest(
    val collectionId: String,
    val remarks: String,
)

data class VerifyCollectionResponse(
    val success: Boolean = false,
    val collection: CustomerCollectionRow? = null,
    val error: String? = null,
)

/** Collector corrects their own still-pending collection. All fields but
 *  `collectionId` are optional — only the changed ones are sent. */
data class CorrectCollectionRequest(
    val collectionId: String,
    val amount: Double? = null,
    val collectionDate: String? = null,
    val paymentMode: String? = null,
    val transactionReference: String? = null,
    val notes: String? = null,
)

// ── Loan Desk DTOs ──────────────────────────────────────────────────
//
// Mirrors `enrichLoanCaseForMobile` on the server: the same row shape
// is returned by all three list endpoints (Sales / Legal Manager /
// Legal Team). The mobile UI only renders a subset of these fields,
// but keeping the full payload lets later screens (case detail,
// audit log) reuse the same DTO without a second fetch.

/** POST /api/postsales/loans/upload-document — per-slot checklist attach. */
data class UploadLoanDocumentRequest(
    val loanCaseId: String,
    val index: Int,
    val storageId: String,
    val fileName: String? = null,
)

data class UploadLoanDocumentResponse(
    val success: Boolean = false,
    val error: String? = null,
    val attached: Boolean = false,
    val alreadyUploaded: Boolean = false,
    val document: UploadedLoanDocument? = null,
    val loanCase: LoanCaseRow? = null,
)

data class UploadedLoanDocument(
    val loanCaseId: String? = null,
    val label: String = "",
    val storageId: String = "",
    val fileName: String = "",
    val contentType: String? = null,
    val size: Long? = null,
    val url: String? = null,
)

data class DeleteLoanDocumentRequest(
    val loanCaseId: String,
    val label: String,
    val storageId: String,
)

data class LoanDocumentMutationResponse(
    val success: Boolean = false,
    val deleted: Boolean = false,
    val loanCase: LoanCaseRow? = null,
    val error: String? = null,
)

data class LoanCaseDocument(
    val label: String = "",
    val storageId: String? = null,
    val fileName: String? = null,
    val approved: Boolean? = null,
)

data class LoanCaseRow(
    @com.google.gson.annotations.SerializedName("_id") val id: String,
    val caseId: String,
    val bookingId: String,
    val name: String = "",
    val phone: String = "",
    val amount: Double = 0.0,
    val location: String = "",
    val date: String? = null,
    val statusLabel: String = "",
    val status: String = "",
    // Loan workflow stage (loan_initiation, document_collection, ...);
    // decides whether uploads attach now or on Submit. Older servers omit it.
    val currentLoanStage: String? = null,
    val applicantType: String? = null,
    val requestedAmount: Double? = null,
    val sanctionedAmount: Double? = null,
    val documentsChecklist: List<LoanCaseDocument> = emptyList(),
    val documentLabels: List<String> = emptyList(),
    val documentCount: Int = 0,
    val legalAssignedStaffId: String? = null,
    val legalAssignedName: String? = null,
    val legalAssignedAt: String? = null,
    val legalRejectionRemarks: String? = null,
    val legalClearedAt: String? = null,
    val legalClearedByName: String? = null,
    val submittedByStaffId: String? = null,
    val submittedByName: String? = null,
    val bookingRefNo: String? = null,
    val projectName: String? = null,
    val plotNo: String? = null,
)

data class LoanDeskCasesResponse(
    val success: Boolean = false,
    val cases: List<LoanCaseRow> = emptyList(),
    val error: String? = null,
)

data class LegalStaffRow(
    @com.google.gson.annotations.SerializedName("_id") val id: String,
    val name: String = "",
    val designation: String? = null,
    val department: String? = null,
    val employeeId: String? = null,
)

data class LegalStaffListResponse(
    val success: Boolean = false,
    val staff: List<LegalStaffRow> = emptyList(),
    val error: String? = null,
)

/** One document slot — paired storageId + fileName. The server fills
 *  the checklist labels from the loan applicant type, matching on
 *  label name (case-insensitive) so the mobile picker only has to
 *  send the four files it actually has. */
data class SubmitLoanDocument(
    val label: String,
    val storageId: String,
    val fileName: String? = null,
)

data class SubmitLoanRequest(
    val caseId: String,
    val applicantType: String, // business | salaried | pension
    val requestedAmount: Double? = null,
    val documents: List<SubmitLoanDocument>,
)

data class AssignLoanRequest(
    val loanCaseId: String,
    val legalStaffId: String,
    val legalStaffName: String,
)

data class LoanCaseIdBody(val loanCaseId: String)

data class LegalRejectLoanRequest(
    val loanCaseId: String,
    val remarks: String,
)

data class LoanCaseEnvelope(
    val success: Boolean = false,
    val loanCase: LoanCaseRow? = null,
    val error: String? = null,
)

// ── SV outcome (mobile) ───────────────────────────────────────────
// Used when the field staff records an outcome on a pure SV from
// the CompleteCpVisitBottomSheet. Mirrors the CP SetOutcomeRequest
// but accepts the richer not_interested fields the SV backend
// allows. `id` is a siteVisits._id.
data class SetSiteVisitOutcomeRequest(
    val id: String,
    /** interested | not_interested | follow_up | converted_to_booking | other */
    val outcome: String,
    val postponeReasons: List<String>? = null,
    val notInterestedReasons: List<String>? = null,
    val notInterestedDetails: List<SvNotInterestedDetail>? = null,
    val notes: String? = null,
    /** For outcome=follow_up: when the assigned telecaller should call back. */
    val followupDueDate: String? = null,
    val followupDueTime: String? = null,
    /** Booking Follow Up: ticked reason keys + their fields (SvFollowUpRules). */
    val followUpReasons: List<String>? = null,
    val followUpDetails: Map<String, Any>? = null,
)

data class SiteVisitQrScanRequest(val qrData: String)

data class SiteVisitQrScanResponse(
    val success: Boolean = false,
    val visit: ScannedSiteVisit? = null,
    val error: String? = null,
)

data class ScannedSiteVisit(
    val _id: String,
    val status: String? = null,
    val outcome: String? = null,
    val notes: String? = null,
    val scheduledDate: String? = null,
    val scheduledTime: String? = null,
    val canStartCounselling: Boolean = false,
    // The assigned BDO / Site Incharge / admin can open the outcome page while
    // counselling is already in progress (on_counselling).
    val canRecordOutcome: Boolean = false,
    // MMS-278: set by the first QR scan (the SV is then On Site). A later scan
    // opens the SV page straight away.
    val qrScannedAt: Long? = null,
    val expectedAttendeeCount: Int? = null,
    // Nullable: Gson writes null (not the default) when the backend sends
    // "attendees": null, and iterating that null crashed the QR scan flow.
    val attendees: List<ScannedSiteVisitAttendee>? = null,
    val foodPreferences: String? = null,
    val project: ScannedSiteVisitProject? = null,
    val lead: ScannedSiteVisitLead? = null,
    val client: ScannedSiteVisitClient? = null,
    val bdoStaff: ScannedSiteVisitStaff? = null,
    val telecallerStaff: ScannedSiteVisitStaff? = null,
    val inchargeStaff: ScannedSiteVisitStaff? = null,
)

data class ScannedSiteVisitProject(
    val name: String? = null,
    val projectName: String? = null,
)

data class ScannedSiteVisitLead(
    val clientName: String? = null,
    val contactName: String? = null,
    val mobileNumber: String? = null,
    val mobileNumberNormalized: String? = null,
    val profession: String? = null,
    val temperature: String? = null,
)

data class ScannedSiteVisitClient(
    val clientName: String? = null,
    val mobileNumber: String? = null,
    val mobileNumberNormalized: String? = null,
    val profession: String? = null,
)

data class ScannedSiteVisitStaff(
    // Backend staffSummary sends the staff `_id`; the app uses it to authorise
    // the assigned Site Incharge / BDO for start-counselling + outcome even
    // before the broadened backend flags are deployed.
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val name: String? = null,
)

data class ScannedSiteVisitAttendee(
    val name: String? = null,
    val relation: String? = null,
    val age: String? = null,
    val isVeg: Boolean? = null,
    val notes: String? = null,
)

data class PostponeSiteVisitRequest(
    val id: String,
    val scheduledDate: String,
    val scheduledTime: String? = null,
    val reason: String? = null,
)

data class CancelSiteVisitRequest(
    val id: String,
    val reason: String? = null,
)

data class SvNotInterestedDetail(
    val reason: String,
    val detail: String? = null,
)

/**
 * Booking outcome path — drops a booking row keyed off the SV's
 * project. The mobile sheet collects clientName, mobileNumber, plot,
 * bookingDate, plus optional pricing fields. Backend approval
 * workflow (pending_gm → CRM → VP) kicks in once the row lands.
 */
data class ConvertSiteVisitToBookingRequest(
    val id: String,
    val plotId: String,
    val clientName: String,
    val mobileNumber: String,
    val bookingDate: String,
    val bookingType: String? = null,
    val propertyType: String? = null,
    val bookingMode: String? = null,
    val bookingCost: Double? = null,
    val advanceAmount: Double? = null,
    val paymentMode: String? = null,
    val notes: String? = null,
    val originalTelecallerStaffId: String? = null,
)

data class ConvertSiteVisitToBookingResponse(
    val success: Boolean,
    val bookingId: String? = null,
    val siteVisitId: String? = null,
    val error: String? = null,
)

/** Single-id payload shared by every SV lifecycle transition route. */
data class SiteVisitIdRequest(val id: String)

/** QR scan → On Site. lat / lng / accuracyM are null when the phone had no GPS fix. */
data class SiteVisitOnSiteRequest(
    val id: String,
    val lat: Double? = null,
    val lng: Double? = null,
    val accuracyM: Float? = null,
)

/**
 * MMS-278: AI outcome suggestion. `status`: disabled | waiting_for_audio |
 * queued | submitted | completed | failed. Keys match SvOutcomeAnswers.kt;
 * "unknown" when the talk did not cover it.
 */
data class SvAiSuggestionResponse(
    val success: Boolean = false,
    val enabled: Boolean = false,
    val status: String? = null,
    val error: String? = null,
    val suggestion: SvAiSuggestion? = null,
)

/** MMS-278: Airix live session for the SV counselling recording. */
data class SvLiveSessionResponse(
    val success: Boolean = false,
    val enabled: Boolean = false,
    val sessionId: String? = null,
    val wsUrl: String? = null,
    val expiresAt: String? = null,
    val error: String? = null,
)

/** MMS-278: CP meeting AI suggestion; `outcomeLabel` is ready to show. */
data class CpAiSuggestionResponse(
    val success: Boolean = false,
    val enabled: Boolean = false,
    val status: String? = null,
    val error: String? = null,
    val suggestion: CpAiSuggestion? = null,
)

data class CpAiSuggestion(
    val suggestedOutcome: String? = null,
    val outcomeLabel: String? = null,
    val confidence: String? = null,
    val summary: String? = null,
)

data class SvAiSuggestion(
    val suggestedOutcome: String? = null,
    val confidence: String? = null,
    val summary: String? = null,
    val incomeRange: String? = null,
    val budgetPreferred: String? = null,
    val repaymentMode: String? = null,
    val propertyType: String? = null,
    val bookingReasons: List<String>? = null,
    val followUpReasons: List<String>? = null,
)

/** MMS-278: outcome questions (keys in SvOutcomeAnswers.kt). */
data class SiteVisitOutcomeAnswersRequest(
    val id: String,
    /** converted_to_booking | follow_up */
    val outcome: String,
    val outcomeAnswers: Map<String, Any>,
)

data class SiteVisitSessionAudioRequest(
    val id: String,
    val storageId: String,
    val durationMs: Long? = null,
)

data class AssignFollowUpCpRequest(
    val id: String,
    val assignedStaffId: String,
    /** yyyy-MM-dd */
    val scheduledDate: String,
    /** HH:mm */
    val scheduledTime: String? = null,
    val notes: String? = null,
    val visitAddress: String? = null,
)

data class AssignFollowUpCpResponse(
    val success: Boolean = false,
    val clientPlaceVisitId: String? = null,
    val fieldVisitId: String? = null,
    val error: String? = null,
)

data class CpMeetingAudioRequest(
    /** The CP trip (fieldVisits) id or the CP visit id. */
    val visitId: String,
    val storageId: String,
    val durationMs: Long? = null,
    /** The arrival photo the app is still holding for the OTP call. */
    val arrivalPhotoStorageId: String? = null,
)

// ── Enriched CP visit detail (mirrors web clientPlaceVisits.get) ──────────
// Every field is optional because (a) older rows pre-date some columns and
// (b) the backend returns the doc as-is. Defensive nullability prevents
// Gson from blowing up when a key is missing.

/**
 * One participant of a Joint CP. Each trip/path is tracked separately, while
 * the lower-level participant owns the shared outcome and the higher level
 * reviews it.
 */
data class JointCpParticipant(
    val staffId: String? = null,
    val staffName: String? = null,
    val isPrimary: Boolean = false,
    val status: String? = null,
    val outcome: String? = null,
    val notes: String? = null,
    val clientMet: Boolean? = null,
    val startedAt: Long? = null,
    val completedAt: Long? = null,
    val distanceMeters: Double? = null,
    val outOfGeofence: Boolean = false,
    val templateId: String? = null,
    val templateName: String? = null,
    val templateLevel: Int? = null,
    val workflowRole: String? = null,
    val routeColor: String? = null,
    val fieldVisitId: String? = null,
    val readyAt: Long? = null,
    val readyLat: Double? = null,
    val readyLng: Double? = null,
    val readyAccuracyMeters: Double? = null,
    val readyFieldVisitId: String? = null,
)

/**
 * Joint CP roll-up. Null on every other CP type, so a null check is the same
 * as "this is a normal single-staff visit".
 */
data class JointCpSummary(
    val participants: List<JointCpParticipant>? = null,
    // Legacy display aliases only. Workflow authority comes from each
    // participant's server-resolved IAM template role, never staff order.
    val leadStaffName: String? = null,
    val leadStaffId: String? = null,
    // The other participant, who travels but records no outcome.
    val companionNames: List<String>? = null,
    val totalCount: Int = 0,
    val workflow: JointCpWorkflow? = null,
)

data class JointCpWorkflowResponse(
    val success: Boolean,
    val visit: CpVisitDetail? = null,
    val workflow: JointCpWorkflow? = null,
    val creditedStaffIds: List<String>? = null,
    val alreadyCompleted: Boolean? = null,
    val error: String? = null,
    val code: String? = null,
    val requiredRadiusMeters: Double? = null,
    val maximumAccuracyMeters: Double? = null,
    val maximumLocationAgeMs: Long? = null,
)

data class JointCpWorkflow(
    val state: String? = null,
    val actorRole: String? = null,
    val outcomeOwnerStaffId: String? = null,
    val outcomeOwnerName: String? = null,
    val outcomeOwnerTemplateName: String? = null,
    val outcomeOwnerTemplateLevel: Int? = null,
    val reviewerStaffId: String? = null,
    val reviewerName: String? = null,
    val reviewerTemplateName: String? = null,
    val reviewerTemplateLevel: Int? = null,
    val canRequestOtp: Boolean = false,
    val canSubmitOutcome: Boolean = false,
    val canReview: Boolean = false,
    val canCompleteReview: Boolean = false,
    // True after this bearer has explicitly swiped and the server accepted a
    // fresh <=100 m proximity check. The reviewer never receives an OTP.
    // Null means the server did not confirm readiness. The reviewer must still
    // receive the proximity action so a partial/mixed rollout cannot deadlock.
    val actorReady: Boolean? = null,
    val separationMeters: Double? = null,
    val isWithinCompletionRadius: Boolean = false,
    val requiredRadiusMeters: Double = 100.0,
    val outcomeRevision: Long? = null,
    val outcome: String? = null,
    @JsonAdapter(FlexibleDisplayStringDeserializer::class)
    val outcomeSummary: String? = null,
    val reviewerRemark: String? = null,
    val creditedStaffIds: List<String>? = null,
    val reviewedByName: String? = null,
    val reviewedByTemplateName: String? = null,
    val completedAt: Long? = null,
    // Each participant's OWN trip. The CP row's effectiveStatus / arrivalProof
    // come from the parent field visit (the owner's), so these are the only
    // per-participant truth the workflow carries.
    val ownerFieldVisitId: String? = null,
    val reviewerFieldVisitId: String? = null,
    val ownerTripStatus: String? = null,
    val reviewerTripStatus: String? = null,
    val submittedAt: Long? = null,
    val reviewedAt: Long? = null,
)

/** Accepts the legacy string and the newer structured Joint CP summary. */
class FlexibleDisplayStringDeserializer : JsonDeserializer<String?> {
    override fun deserialize(
        json: JsonElement?,
        typeOfT: Type?,
        context: JsonDeserializationContext?,
    ): String? {
        if (json == null || json.isJsonNull) return null
        if (json.isJsonPrimitive) return json.asJsonPrimitive.asString
        if (!json.isJsonObject) return json.toString()

        val objectValue = json.asJsonObject
        val preferredKeys = listOf("summary", "text", "label", "outcome", "notes", "value")
        preferredKeys.forEach { key ->
            objectValue.get(key)?.takeIf { it.isJsonPrimitive }?.asString
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return objectValue.entrySet()
            .mapNotNull { (_, value) -> value.takeIf { it.isJsonPrimitive }?.asString?.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" • ")
            .takeIf { it.isNotEmpty() }
    }
}

data class JointCpLocationRequest(
    val id: String,
    val fieldVisitId: String?,
    val lat: Double,
    val lng: Double,
    val accuracyMeters: Float? = null,
    val capturedAt: Long = System.currentTimeMillis(),
)

data class JointCpSubmitReviewRequest(
    val id: String,
    // Optional on the server, where it is only a cross-check and is validated
    // as a strict fieldVisits id. Send null (omitted by Gson) rather than a CP
    // id, which fails with ArgumentValidationError.
    val fieldVisitId: String?,
    val lat: Double? = null,
    val lng: Double? = null,
    val accuracyMeters: Float? = null,
    val capturedAt: Long = System.currentTimeMillis(),
    val arrivalPhotoStorageId: String? = null,
    val expectedOutcomeRevision: Long? = null,
)

data class JointCpCompleteReviewRequest(
    val id: String,
    val expectedOutcomeRevision: Long,
    val reviewerRemark: String,
)

data class CpVisitDetailResponse(
    val success: Boolean,
    val visit: CpVisitDetail? = null,
    val error: String? = null,
)

// Marketing CP visits list response — used by Home today's trip merge.
// Each visit is the enriched clientPlaceVisits row (same shape as
// `CpVisitDetail` minus arrival proof we don't need for the home card).
data class CpOtpAssistRequest(
    val clientPlaceVisitId: String,
    val lat: Double? = null,
    val lng: Double? = null,
    val remark: String? = null,
)

data class CpOtpAssistResponse(
    val success: Boolean = false,
    val gmName: String? = null,
    val error: String? = null,
)

/**
 * [sourceType] mirrors the backend's `otpAssistSourceTypeValidator`. Mobile
 * always reveals from a CP row, but the field is sent explicitly so the same
 * route can serve a site-visit source later without a contract change.
 */
data class CpOtpRevealRequest(
    val sourceId: String,
    val sourceType: String = "client_place_visit",
)

/**
 * Every field is nullable because the server answers refusals on this same
 * shape (`{ success: false, error }`) — "no active OTP", "already verified",
 * "visit is already completed". Gson does not apply Kotlin defaults to an
 * explicit JSON null, so a non-null `otp` here would fail the whole parse.
 */
data class CpOtpRevealResponse(
    val success: Boolean = false,
    val fieldVisitId: String? = null,
    val clientPlaceVisitId: String? = null,
    val otp: String? = null,
    val contactPhoneMasked: String? = null,
    val resendCount: Int? = null,
    val attempts: Int? = null,
    val assignedStaffName: String? = null,
    val placeName: String? = null,
    val error: String? = null,
)

data class CpOtpRevealCopiedRequest(val fieldVisitId: String)

data class MyMarketingCpVisitsResponse(
    val success: Boolean,
    val total: Int? = null,
    // Nullable because Gson writes explicit JSON null through Kotlin defaults.
    // Use safeVisits at call sites so a no-data response never crashes a list.
    val visits: List<CpVisitDetail>? = null,
    // Echoed by the server so mobile can fail closed if an older endpoint
    // ignores scope=direct and returns a wider hierarchy.
    val scope: String? = null,
    val viewerStaffId: String? = null,
    val hasDirectReports: Boolean? = null,
    val directReportCount: Int? = null,
    // Nullable because the legacy endpoint can explicitly serialize this
    // additive field as null. Gson does not apply Kotlin defaults for null.
    val directReportIds: List<String>? = null,
    val nextCursor: String? = null,
    val hasMore: Boolean? = null,
    val error: String? = null,
) {
    val safeDirectReportIds: List<String>
        get() = directReportIds.orEmpty()

    val safeVisits: List<CpVisitDetail>
        get() = visits.orEmpty()
}

data class CpVisitFilterOption(
    @com.google.gson.annotations.SerializedName(value = "id", alternate = ["_id", "value"])
    val id: String? = null,
    val name: String? = null,
    val label: String? = null,
    val employeeId: String? = null,
    val designation: String? = null,
    val department: String? = null,
    val count: Int? = null,
)

data class CpCompletedCountResponse(
    val success: Boolean = false,
    val date: String? = null,
    val staffId: String? = null,
    val completedCount: Int = 0,
    val visitIds: List<String>? = null,
    val error: String? = null,
    val code: String? = null,
) {
    val safeVisitIds: List<String>
        get() = visitIds.orEmpty()
}

data class CpVisitFilterOptionsResponse(
    val success: Boolean = false,
    val fieldStaff: List<CpVisitFilterOption>? = null,
    val telecallers: List<CpVisitFilterOption>? = null,
    val statuses: List<CpVisitFilterOption>? = null,
    val outcomes: List<CpVisitFilterOption>? = null,
    val cpTypes: List<CpVisitFilterOption>? = null,
    val error: String? = null,
)

data class SiteVisitFilterOptionsResponse(
    val success: Boolean = false,
    val projects: List<CpVisitFilterOption>? = null,
    val lmos: List<CpVisitFilterOption>? = null,
    val fieldStaff: List<CpVisitFilterOption>? = null,
    val statuses: List<CpVisitFilterOption>? = null,
    val error: String? = null,
)

data class CpVisitDetail(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    // Stable 10-digit snapshot used by server-side phone search. Some legacy
    // rows no longer have a resolvable lead/client link, so retain this value.
    val mobileNumberNormalized: String? = null,
    // Returned by create and participant-aware list reads so mobile can
    // reconcile a mutation whose HTTP response was lost after commit.
    val requestId: String? = null,
    val leadId: String? = null,
    val clientId: String? = null,
    val clientPlaceId: String? = null,
    val origin: String? = null,
    val telecallerStaffId: String? = null,
    val assignedStaffId: String? = null,
    val assignedAt: Long? = null,
    val scheduledDate: String? = null,
    val activityDate: String? = null,
    val scheduledTime: String? = null,
    val status: String? = null,
    // Server-normalized parent/trip status. Prefer this whenever the updated
    // endpoint supplies it so Android and web classify repaired legacy rows
    // identically while retaining local fallback for older deployments.
    val effectiveStatus: String? = null,
    val clientMet: Boolean? = null,
    val clientMetAt: Long? = null,
    val clientNoShowReason: String? = null,
    val outcome: String? = null,
    val postponeReasons: List<String>? = null,
    // CP type — set at creation, drives the Gift Distribution /
    // Old Client / Collection CP post-arrival branches on mobile.
    // Server-side this lives on the clientPlaceVisits row and is
    // returned by /api/marketing/clientPlaceVisits/my; Gson silently
    // drops it without this field, leaving every merged CP row
    // looking like a generic Direct CP downstream.
    val cpType: String? = null,
    // The visit purpose selected under Joint CP. Null for ordinary CP types.
    val jointCpCategory: String? = null,
    // Joint CP participants. Null for every other cpType.
    val joint: JointCpSummary? = null,
    val convertedSiteVisitId: String? = null,
    val convertedBookingId: String? = null,
    val fieldVisitId: String? = null,
    val notes: String? = null,
    val completedAt: Long? = null,
    val cancelledAt: Long? = null,
    // Out-of-geofence completion approval (top-level in the mobile compact
    // list shape — this is what /clientPlaceVisits/my deserializes into).
    val approvalGmName: String? = null,
    val rejectRemark: String? = null,
    val reassignedFromRejection: Boolean? = null,
    // Client-not-met auto-reschedule (see TodayVisit for semantics).
    val rescheduleCount: Int? = null,
    val lastNotMetDate: String? = null,
    val clientUnavailableWarning: Boolean? = null,
    val expectedAttendeeCount: Int? = null,
    val foodPreferences: String? = null,
    val vehiclePreference: String? = null,
    // Pure-SV detail envelopes expose the assigned driver on the root visit,
    // while CP-linked SVs keep the same values inside proposedSiteVisit.
    val driverName: String? = null,
    val driverPhone: String? = null,
    val isBookingCompleted: Boolean? = null,
    val createdAt: Long? = null,
    val updatedAt: Long? = null,
    // SV-via-CP path: when the telecaller pre-fixed an SV via the
    // dialer's "same area" routing, the CP visit carries the full SV
    // payload here. Mobile uses this to lock the outcome sheet to the
    // Site Visit tab and pre-fill the form with the telecaller's plan.
    val proposedSiteVisit: ProposedSiteVisit? = null,
    val attendees: List<CpVisitAttendee>? = null,
    // CP-level projectId picked when the CP was created (see the
    // mobile / web CP create form's Project field). Used by the SV
    // outcome form to pre-fill the project picker when the CP was
    // manually created (no proposedSiteVisit) instead of forcing
    // the field staff to re-pick the same project.
    val projectId: String? = null,
    // Joined references the web `enrichVisit` helper attaches:
    val lead: CpVisitLead? = null,
    val client: CpVisitClient? = null,
    val telecaller: CpVisitStaff? = null,
    val assignedStaff: CpVisitStaff? = null,
    val clientPlace: CpVisitPlace? = null,
    val fieldVisit: CpVisitFieldVisit? = null,
    val arrivalProof: CpVisitArrivalProof? = null,
    /** Resolved project row from `enrichVisit` — used to label the SV picker. */
    val project: CpVisitProject? = null,
    /**
     * Pre-resolved site-incharge staff row. Only the pure-SV detail
     * path populates this (`getForMobileId` synthesizes it when there
     * is no linked CP). For CP-converted SVs the incharge still has to
     * be looked up via `proposedSiteVisit.inchargeStaffId` against the
     * staff list endpoint.
     */
    val inchargeStaff: CpVisitStaff? = null,
    // Fleet "completed offline" signal — mirrors the TodayVisit field
    // so the SV overview can unlock outcome buttons for staff who
    // didn't start a live trip.
    val completedOffline: Boolean? = null,
)

data class CpVisitProject(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val name: String? = null,
)

/**
 * Telecaller's pre-fixed SV details snapshot. When non-null on a
 * CP visit, the mobile bottom sheet locks to Site Visit mode and
 * surfaces these fields as read-only with Reject / Confirm buttons.
 */
data class ProposedSiteVisit(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val projectId: String? = null,
    val scheduledDate: String? = null,
    val scheduledTime: String? = null,
    val inchargeStaffId: String? = null,
    val hodStaffId: String? = null,
    val bdoStaffId: String? = null,
    val avpStaffId: String? = null,
    val gmStaffId: String? = null,
    val seniorManagerStaffId: String? = null,
    // SV status + the surrounding signals the stepper needs to mirror
    // the web's progress logic. Without these, mobile only reads
    // `status` and misses the "vehicle assigned" auto-advance + the
    // driver-side timestamp boosts (travelDeskStartedAt etc.).
    val status: String? = null,
    // The SV's OWN terminal fields. For a CP-linked SV the top-level envelope
    // carries the linked CP's identity (including the CP's outcome), so the SV
    // outcome must be read from here — otherwise a converted CP's outcome falsely
    // locks the SV's outcome buttons.
    val outcome: String? = null,
    val convertedBookingId: String? = null,
    val cancelledAt: Long? = null,
    val pickupTime: String? = null,
    val travelMode: String? = null,
    val vehicleId: String? = null,
    val travelAgencyId: String? = null,
    // Cab driver contact (for the "Call driver" button on the SV overview).
    val driverName: String? = null,
    val driverPhone: String? = null,
    val pickedUpAt: Long? = null,
    val arrivedSiteAt: Long? = null,
    val consultingAt: Long? = null,
    val consultingVerifiedByStaffId: String? = null,
    val pickedFromSiteAt: Long? = null,
    val droppedAt: Long? = null,
    val completedAt: Long? = null,
    val travelDeskArrivedAt: Long? = null,
    val travelDeskStartedAt: Long? = null,
    val travelDeskOnSiteAt: Long? = null,
    val travelDeskPickedFromSiteAt: Long? = null,
    val travelDeskEndedAt: Long? = null,
    // MMS-278: QR scan (On Site, In Time), follow-up CP link, session audio.
    val qrScannedAt: Long? = null,
    val qrScannedByStaffId: String? = null,
    val counsellingStartedAt: Long? = null,
    val counsellingStoppedAt: Long? = null,
    val followUpClientPlaceVisitId: String? = null,
    val sessionAudioStorageId: String? = null,
    val pickupAddress: String? = null,
)

data class MmsFleetDriverTripsResponse(
    val success: Boolean = false,
    val trips: List<MmsFleetDriverTrip> = emptyList(),
    // Sent only when trips is empty — says which filter dropped the rows.
    // Null against a backend that predates it.
    val diagnostics: MmsFleetDriverTripsDiagnostics? = null,
    val error: String? = null,
)

/** Counts explaining an empty driver trip list. See diagnoseForStaff. */
data class MmsFleetDriverTripsDiagnostics(
    val searchedPhone: String? = null,
    val notDriver: Boolean? = null,
    val reason: String? = null,
    val indexedRows: Int? = null,
    val scannedRows: Int? = null,
    val phoneMatched: Int? = null,
    val droppedCancelled: Int? = null,
    val droppedNoVehicle: Int? = null,
    val droppedExternalAgency: Int? = null,
    val kept: Int? = null,
) {
    /** One-line summary for the empty state. */
    fun summary(): String = when {
        notDriver == true || reason == "staff_not_driver" ->
            "This staff account is not configured as a fleet driver."
        (phoneMatched ?: 0) == 0 ->
            "No trip is assigned to $searchedPhone (checked ${scannedRows ?: 0} visits)."
        (droppedExternalAgency ?: 0) > 0 ->
            "${droppedExternalAgency} trip(s) matched your number but their travel " +
                "agency is marked External, so they belong to the Travel Desk, not the fleet."
        (droppedCancelled ?: 0) > 0 ->
            "${droppedCancelled} matching trip(s) are cancelled."
        (droppedNoVehicle ?: 0) > 0 ->
            "${droppedNoVehicle} matching trip(s) have no vehicle assigned yet."
        else -> "Matched ${phoneMatched} trip(s) but none are active fleet trips."
    }
}

data class MmsFleetDriverActionResponse(
    val success: Boolean = false,
    val trip: MmsFleetDriverTrip? = null,
    val error: String? = null,
)

data class MmsFleetDriverSiteVisitRequest(
    val siteVisitId: String,
)

data class MmsFleetDriverStartRequest(
    val siteVisitId: String,
    val photoIds: List<String>,
    val startKm: Double? = null,
)

data class MmsFleetDriverEndRequest(
    val siteVisitId: String,
    val photoIds: List<String>,
    val endKm: Double? = null,
)

data class MmsFleetDriverTrip(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val scheduledDate: String? = null,
    val scheduledTime: String? = null,
    val pickupAddress: String? = null,
    val pickupLat: Double? = null,
    val pickupLng: Double? = null,
    val pickupGoogleMapsLink: String? = null,
    val pickupTime: String? = null,
    val driverName: String? = null,
    val driverPhone: String? = null,
    val travelDeskArrivedAt: Long? = null,
    val travelDeskStartedAt: Long? = null,
    val travelDeskOnSiteAt: Long? = null,
    val travelDeskPickedFromSiteAt: Long? = null,
    val travelDeskEndedAt: Long? = null,
    val travelDeskStartKm: Double? = null,
    val travelDeskEndKm: Double? = null,
    val travelDeskStartPhotoIds: List<String> = emptyList(),
    val travelDeskEndPhotoIds: List<String> = emptyList(),
    val phase: String? = null,
    val canOperateToday: Boolean? = null,
    val km: Double? = null,
    val project: MmsFleetDriverProject? = null,
    val vehicle: MmsFleetDriverVehicle? = null,
)

data class MmsFleetDriverProject(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val name: String? = null,
)

data class MmsFleetDriverVehicle(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val vehicleNumber: String? = null,
    val type: String? = null,
)

data class CpVisitAttendee(
    val name: String? = null,
    val relation: String? = null,
    val age: String? = null,
    val isVeg: Boolean? = null,
    val notes: String? = null,
)

data class CpVisitLead(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val contactName: String? = null,
    val mobileNumber: String? = null,
    val city: String? = null,
    val preferredArea: String? = null,
    val followUpStatus: String? = null,
    val temperature: String? = null,
    val manualProfile: CpVisitLeadManualProfile? = null,
)

data class CpVisitLeadManualProfile(
    val clientName: String? = null,
)

data class CpVisitClient(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val clientName: String? = null,
    val mobileNumber: String? = null,
    val city: String? = null,
)

data class CpVisitStaff(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    // The Convex `staff` row stores the display label as `name`. The
    // enrichVisit helper returns the raw row, so the wire field really
    // is `name` — not `staffName`. Previously we only declared
    // `staffName`, which meant assignedStaff/telecaller/incharge reads
    // were silently null (mobile BDO showed "AKASH.B" forever because
    // the real value was hiding behind the wrong field name).
    val name: String? = null,
    val staffName: String? = null,
    val staffCode: String? = null,
)

data class CpVisitPlace(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val name: String? = null,
    val address: String? = null,
    val formattedAddress: String? = null,
    val landmark: String? = null,
    val city: String? = null,
    val state: String? = null,
    val pincode: String? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    val googleMapsLink: String? = null,
    val contactPerson: String? = null,
    val contactPhone: String? = null,
)

data class CpVisitFieldVisit(
    @com.google.gson.annotations.SerializedName("_id") val id: String? = null,
    val status: String? = null,
    val startedAt: Long? = null,
    val completedAt: Long? = null,
    val distanceMeters: Double? = null,
    val durationMinutes: Double? = null,
)

data class CpVisitArrivalProof(
    val photoStorageId: String? = null,
    val photoUrl: String? = null,
    val otpVerifiedAt: Long? = null,
    val otpRequestedAt: Long? = null,
    val gpsLat: Double? = null,
    val gpsLng: Double? = null,
    val distanceFromPlaceMeters: Double? = null,
)

data class AssignedPlace(
    @com.google.gson.annotations.SerializedName("_id") val id: String,
    val name: String,
    val address: String? = null,
    val type: String? = null,
    val lat: Double? = null,
    val lng: Double? = null,
    val contactPerson: String? = null,
    val contactPhone: String? = null
)

data class AssignedPlacesResponse(
    val success: Boolean,
    val data: List<AssignedPlace>? = null
)

data class TodayVisit(
    @com.google.gson.annotations.SerializedName("_id") val id: String,
    val clientPlaceId: String,
    val scheduledDate: String,
    val status: String,
    val mobileStatus: String? = null,
    val reachingRadiusMeters: Int? = null,
    val placeName: String? = null,
    val placeAddress: String? = null,
    val placeType: String? = null,
    val placeLat: Double? = null,
    val placeLng: Double? = null,
    // KOS-37: surfaced for CP-visit aware UI on home today-card and Complete-Visit screen.
    val tripType: String? = null,
    val clientPlaceVisitId: String? = null,
    val leadName: String? = null,
    val leadPhone: String? = null,
    val cpVisit: CpVisitState? = null,
    // Joint CP participants, carried onto the list row so a card can name BOTH
    // staff. Null for every other cpType.
    val joint: JointCpSummary? = null,
    // Out-of-geofence completion approval (top-level in the compact list shape).
    // approvalGmName is the GM the staff is waiting on; rejectRemark +
    // reassignedFromRejection surface a bounced-back completion.
    val approvalGmName: String? = null,
    val rejectRemark: String? = null,
    val reassignedFromRejection: Boolean? = null,
    // Client-not-met auto-reschedule: how many times this visit has bounced on
    // "client not met", the last not-met date, and — once the client has been
    // not-met 3+ times in a row — a warning flag for the card.
    val rescheduleCount: Int? = null,
    val lastNotMetDate: String? = null,
    val clientUnavailableWarning: Boolean? = null,
    @com.google.gson.annotations.SerializedName(
        value = "scheduledStartTime",
        alternate = ["scheduledStart", "startTime", "meetingStartTime", "scheduledFrom", "fromTime", "startAt", "scheduledTime", "time", "visitTime", "timeFrom", "appointmentTime"]
    )
    val scheduledStartTime: String? = null,
    @com.google.gson.annotations.SerializedName(
        value = "scheduledEndTime",
        alternate = ["scheduledEnd", "endTime", "meetingEndTime", "scheduledTo", "toTime", "endAt", "timeTo", "visitEndTime"]
    )
    val scheduledEndTime: String? = null,
    // Mobile-only annotation set by the Home merge once we know whether
    // the underlying CP visit carries an SV-fix payload. Server never
    // sends this key so Gson leaves it as the default null on legacy
    // /today-visits rows; the Home merge copies the data class with a
    // non-null value for CP-merge rows. Values:
    //   "sv_cum_cp"  → telecaller-fixed SV verified through a CP
    //   "direct_cp"  → regular CP visit (no SV-fix payload)
    //   "site_visit" → direct site visit (no CP intermediary)
    //   null         → unknown
    val visitCategory: String? = null,
    // Travel-mode metadata for the SV list pill. Populated by the new
    // siteVisits query (`marketing.siteVisits.listForViewerAsMobileVisits`)
    // so the Android list can show "Own Vehicle" for SVs that the
    // office fixed on the client's own vehicle instead of falling
    // through to "No Vehicle Assigned". Legacy /today-visits rows
    // leave these as null and the renderer falls back to the prior
    // visitCategory heuristic. Values mirror the backend's
    // travelModeValidator: "own_vehicle" | "cab" | "external".
    val travelMode: String? = null,
    val vehiclePreference: String? = null,
    val vehicleAssigned: Boolean? = null,
    // Granular (timestamp-merged) SV status from the backend's mobile list
    // query — lets the SV filter separate Started / Picked Up / Completed,
    // which the 5-bucket `status` field above can't. Null on legacy rows;
    // the filter falls back to `status` when it's absent.
    val rawStatus: String? = null,
    // LMO (Lead Management Officer) — the telecaller who owns/created the
    // visit. Shown on the SV/CP cards. SV rows get it from the backend list
    // query; CP rows are mapped from the CpVisitDetail's telecaller.
    val lmoName: String? = null,
    val lmoStaffId: String? = null,
    // BDO (Business Development Officer) — the field officer ASSIGNED to this
    // visit (the visit's own bdoStaffId), supplied by the backend SV list. The
    // card must render THIS, not the signed-in viewer — the old code hardcoded
    // the session user, so every row wrongly showed the logged-in staffer.
    val bdoName: String? = null,
    val bdoStaffId: String? = null,
    val projectId: String? = null,
    val projectName: String? = null,
    // Convex auto-populates `_creationTime` on every doc; we surface it
    // so Today's Trip can sort newest-first regardless of source (legacy
    // fieldVisits route vs CP-merge path). For CP-merge rows where the
    // legacy field is absent, toTodayVisitOrNull seeds this from the
    // CpVisitDetail's stored `createdAt` (same numeric value).
    @com.google.gson.annotations.SerializedName("_creationTime")
    val creationTime: Double? = null,
    // Fleet "completed offline" flow: when the fleet admin marks an
    // expired SV as completed without a live trip, the backend sets
    // completedOffline=true and outcome=null. The site incharge must
    // then record the outcome from their mobile app.
    val completedOffline: Boolean? = null,
    val outcome: String? = null,
    // Free-text notes; carries the "[CP rejected by <name>] <reason>" marker so
    // the SV list can show a distinct "Rejected" badge + reason for an SV whose
    // CP verification was rejected.
    val notes: String? = null,
    // Confirmation state of a fixed SV — "pending" (awaiting CP verification)
    // or "confirmed". Drives the SV list "Fixed" tab (parity with the web
    // pipeline). Staged on the backend mobile mapper; null on rows that
    // predate that deploy, in which case the row falls under Scheduled.
    val confirmationStatus: String? = null,
)

data class CpVisitState(
    val clientMet: Boolean? = null,
    val clientMetAt: Long? = null,
    val clientNoShowReason: String? = null,
    val outcome: String? = null,
    val postponeReasons: List<String>? = null,
    // Visit intent from the CP create form. "gift_distribution"
    // tells the trip flow to skip the booking-outcome sheet after
    // arrival and finalise directly with outcome=gift_distributed.
    val cpType: String? = null,
    // Underlying purpose for a Joint CP. Null for ordinary and legacy visits.
    val jointCpCategory: String? = null,
    // "The trip is over but no outcome was recorded." Computed by the CP list
    // mapper, which can see BOTH the CP row's status and its field visit's.
    // The card's merged status prefers fieldVisit.status, so a response that
    // omitted fieldVisit made a finished trip look in-progress and hid the
    // action that records the missing outcome. Client-side only; never sent by
    // the server, so Gson leaves it null for every other caller.
    val outcomePending: Boolean? = null,
)

data class TodayVisitsResponse(
    val success: Boolean,
    val data: List<TodayVisit>? = null
)

data class MySiteVisitsResponse(
    val success: Boolean,
    val total: Int? = null,
    val visits: List<TodayVisit> = emptyList(),
    val nextCursor: String? = null,
    val hasMore: Boolean? = null,
    val error: String? = null
)

data class TripsResponse(
    val success: Boolean,
    val data: List<GeoTrip>? = null,
    val error: String? = null
)

data class GeoTrip(
    // `tripId` on the Go tracking service, `_id` on the original backend.
    @com.google.gson.annotations.SerializedName(value = "_id", alternate = ["tripId", "id"])
    val id: String,
    val staffId: String,
    val status: String? = null,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val startedAt: Long,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val endedAt: Long? = null,
    val startLat: Double? = null,
    val startLng: Double? = null,
    val endLat: Double? = null,
    val endLng: Double? = null,
    val distanceMeters: Int = 0,
    val durationSeconds: Int = 0,
    val pointCount: Int = 0,
    val placeName: String? = null,
    val placeAddress: String? = null,
    // Trip classification — drives the line colour on the map, mirroring web:
    // on-duty (onDutyCategory set) → amber, field visit (fieldVisitId set) →
    // green, otherwise → blue. vehicleType picks the vehicle marker icon.
    val onDutyCategory: String? = null,
    val fieldVisitId: String? = null,
    val vehicleType: String? = null,
    val vehicleOwnership: String? = null,
    val snappedPath: List<LatLngPoint>? = null,
    val stops: List<GeoTripStop>? = null
)

data class GeoTripStop(
    val lat: Double,
    val lng: Double,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val arrivedAt: Long,
    @com.google.gson.annotations.JsonAdapter(EpochMillisAdapter::class)
    val departedAt: Long,
    val durationMinutes: Int,
    val address: String? = null
)

data class LatLngPoint(
    val lat: Double,
    val lng: Double
)
