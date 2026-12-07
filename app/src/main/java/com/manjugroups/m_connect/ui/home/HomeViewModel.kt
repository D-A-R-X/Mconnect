package com.manjugroups.m_connect.ui.home

import com.manjugroups.m_connect.network.AttendanceReads
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import android.location.Geocoder
import android.util.Log
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.geotrack.AttendanceTrackingGate
import com.manjugroups.m_connect.geotrack.GeoTrackBootstrapSync
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.CompleteVisitRequest
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.MmsFleetDriverTrip
import com.manjugroups.m_connect.network.PunchRequest
import com.manjugroups.m_connect.network.StorageUploader
import com.manjugroups.m_connect.attendance.OfflinePunchQueue
import com.manjugroups.m_connect.attendance.PunchSyncWorker
import com.manjugroups.m_connect.attendance.AttendanceFailure
import com.manjugroups.m_connect.attendance.AttendanceSubmissionGate
import com.manjugroups.m_connect.geotrack.data.GeoTrackDatabase
import com.manjugroups.m_connect.geotrack.data.PendingPunchEntity
import com.manjugroups.m_connect.network.StartVisitRequest
import com.manjugroups.m_connect.network.AssignedPlace
import com.manjugroups.m_connect.network.TodayVisit
import com.manjugroups.m_connect.ui.common.preferredCpClientName
import com.manjugroups.m_connect.ui.common.preferredCpClientPhone
import com.manjugroups.m_connect.ui.marketing.participantFor
import com.manjugroups.m_connect.ui.marketing.resolveCpActivityDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.TimeZone

/**
 * CP statuses that drop a CP off Today's Trip. These are the server's terminal
 * CP statuses (completed / cancelled / postponed) plus legacy aliases. A
 * postponed ("Follow up") CP is closed: the server spawns the next CP as a new
 * row, so keeping the old one showed a dead "Start Trip" card. Held
 * (pending_gm_approval) and joint pending_review CPs stay — Home renders them
 * as non-actionable states.
 */
internal val HOME_HIDDEN_CP_STATUSES = setOf(
    "completed", "complete", "done", "closed", "cancelled", "canceled", "postponed",
)

internal fun isHiddenFromTodayTrips(status: String?): Boolean =
    status?.trim()?.lowercase(Locale.ROOT) in HOME_HIDDEN_CP_STATUSES

/**
 * Home's CP merge reads `/clientPlaceVisits/my` with no date window (overdue and
 * future CPs both show). The route defaults to the newest 10 by scheduled date,
 * so a staffer with 10+ later CPs lost today's. 200 is the route's maximum.
 */
internal const val HOME_CP_MERGE_LIMIT = 200

data class SessionItem(val type: String, val source: String, val time: String)

sealed interface HomeUiState {
    data object Loading : HomeUiState
    data class Loaded(
        // Lenient "clocked in at some point today" (source-agnostic; stays true
        // through a mid-day break). Drives the punch in/out toggle + live ticker.
        val hasOpenSession: Boolean = false,
        // STRICT "an attendance session is open RIGHT NOW". Gates STARTING a new
        // trip so a clocked-out staffer must clock in first — a trip started
        // without an open session wouldn't be tracked (GeoTrack is bounded to
        // the open-session window).
        val hasOpenSessionNow: Boolean = false,
        val completedMinutes: Int = 0,
        val openSessionStartMillis: Long = 0L,
        val firstPunchInMillis: Long = 0L,
        val totalMinutes: Int = 0,
        val sessions: List<SessionItem> = emptyList(),
        val daysPresent: Int = 0,
        val permissionsLeftHrs: Double = 0.0,
        val isPunching: Boolean = false,
        // Trip selection
        val todayVisits: List<TodayVisit> = emptyList(),
        val assignedPlaces: List<AssignedPlace> = emptyList(),
        val showTripSelector: Boolean = false,
        val activeVisitId: String? = null
    ) : HomeUiState
    data class Error(val message: String) : HomeUiState
}

sealed interface PunchEvent {
    data class Success(val message: String) : PunchEvent
    data class Error(val message: String) : PunchEvent
    /** Not an error: e.g. the punch was already recorded elsewhere. */
    data class Info(val message: String) : PunchEvent
}

class HomeViewModel : ViewModel() {

    companion object {
        private const val TAG = "HomeViewModel"
    }

    private val api = ApiService.create()
    private val geoApi = GeoTrackApi.create()
    private val _uiState = MutableStateFlow<HomeUiState>(HomeUiState.Loading)
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private val _punchEvent = MutableSharedFlow<PunchEvent>()
    val punchEvent: SharedFlow<PunchEvent> = _punchEvent.asSharedFlow()

    private val _isVisitsLoading = MutableStateFlow(false)
    val isVisitsLoading: StateFlow<Boolean> = _isVisitsLoading.asStateFlow()

    // Last error from /api/mms-fleet/driver/trips, surfaced so the driver
    // mode My Trips screen can explain why the list is empty instead of
    // pretending nothing came back. null when the driver call succeeded
    // (or wasn't applicable for the current session). Cleared on a fresh
    // load attempt.
    private val _driverTripsError = MutableStateFlow<String?>(null)
    val driverTripsError: StateFlow<String?> = _driverTripsError.asStateFlow()

    private var cachedState: HomeUiState.Loaded? = null
    private var homeLoadGeneration = 0
    private val punchSubmission = AttendanceSubmissionGate()

    fun loadHomeData(bearerToken: String, context: Context? = null) {
        // Flush any offline-queued punches whenever the home screen loads, so a
        // punch taken with no network syncs as soon as the staff is back online
        // and the app is opened. Cheap: the worker no-ops when the queue's empty.
        context?.let { PunchSyncWorker.enqueue(it) }
        val generation = ++homeLoadGeneration
        viewModelScope.launch {
            try {
                val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
                val timeFmt = SimpleDateFormat("hh:mm a", Locale.getDefault())

                val cal = Calendar.getInstance()
                val monthStart = String.format("%04d-%02d-01", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
                // These four reads are independent. Running them serially made
                // Home wait for the sum of every backend response before any
                // attendance/trip content could render.
                val attendanceRead = async {
                    runCatching { AttendanceReads.today(api, bearerToken, today) }.getOrNull()
                }
                val sessionsRead = async {
                    runCatching { AttendanceReads.daySessions(api, bearerToken, today) }.getOrNull()
                }
                val monthRead = async {
                    runCatching {
                        api.getMyAttendance(bearerToken, fromDate = monthStart, toDate = today)
                    }.getOrNull()
                }
                val permissionRead = async {
                    runCatching { api.getPermissionUsage(bearerToken) }.getOrNull()
                }
                val attendance = attendanceRead.await()
                val daySessions = sessionsRead.await()
                if (generation != homeLoadGeneration) return@launch

                val validAttendance = attendance?.takeIf { it.success }
                val validDaySessions = daySessions?.takeIf { it.success }
                val att = validAttendance?.attendance
                val sessions = mutableListOf<SessionItem>()
                var hasOpen = false
                var openNow = false
                var completedMin = 0
                var openSessionStartMillis = 0L
                var firstPunchInMillis = 0L
                var totalMin = 0

                // Did EITHER attendance source answer? When both fail (a network
                // blip, a slow backend) we must not conclude "not clocked in" —
                // see the copy below.
                val attendanceKnown = validAttendance != null || validDaySessions != null

                if (att == null && validDaySessions != null) {
                    // The today-summary call failed but the sessions call
                    // answered. Sessions alone still prove an open session, so
                    // derive from them rather than falling through as "not
                    // clocked in".
                    openNow = AttendanceTrackingGate.isMobileWorkSessionActive(
                        firstPunchIn = validDaySessions.firstPunchIn,
                        hasOpenSession = validDaySessions.hasOpenSession,
                        sessions = validDaySessions.sessions,
                    )
                    hasOpen = AttendanceTrackingGate.isClockedInForToday(
                        firstPunchIn = validDaySessions.firstPunchIn,
                        hasOpenSession = openNow,
                    )
                    firstPunchInMillis = validDaySessions.firstPunchIn?.let { parseMillis(it) } ?: 0L
                }

                if (att != null) {
                    val firstPunchIn = validDaySessions?.firstPunchIn ?: att.firstPunchIn
                    val sourceSessions = validDaySessions?.sessions?.takeIf { it.isNotEmpty() }
                        ?: att.sessions
                    val rawOpenSession = AttendanceTrackingGate.hasOpenSession(
                        att.hasOpenSession,
                        att.sessions,
                    ) || AttendanceTrackingGate.hasOpenSession(
                        validDaySessions?.hasOpenSession,
                        validDaySessions?.sessions,
                    )
                    openNow = AttendanceTrackingGate.isMobileWorkSessionActive(
                        firstPunchIn = firstPunchIn,
                        hasOpenSession = rawOpenSession,
                        sessions = sourceSessions,
                    )
                    hasOpen = AttendanceTrackingGate.isClockedInForToday(
                        firstPunchIn = firstPunchIn,
                        hasOpenSession = openNow,
                    )
                    totalMin = att.totalMinutes ?: 0
                    firstPunchInMillis = firstPunchIn?.let { parseMillis(it) } ?: 0L

                    att.sessions?.forEachIndexed { index, s ->
                        val punchInTime = s.punchInTime?.let { parseTime(it, timeFmt) } ?: ""
                        sessions.add(SessionItem("Punch In", "${s.source ?: "Auto"}", punchInTime))

                        // Track the very first punch-in of the day
                        if (index == 0 && s.punchInTime != null) {
                            firstPunchInMillis = parseMillis(s.punchInTime)
                        }

                        if (s.punchOutTime != null) {
                            // Closed session — add to completed minutes
                            completedMin += s.totalMinutes ?: 0
                            sessions.add(SessionItem("Punch Out", "${s.source ?: "Auto"}", parseTime(s.punchOutTime, timeFmt)))
                        } else {
                            // Open session — grab its start time for live counter
                            s.punchInTime?.let { openSessionStartMillis = parseMillis(it) }
                        }
                    }
                }

                // IMPORTANT: copy from the existing cachedState so the
                // attendance refresh PRESERVES today's visits. Building a
                // fresh Loaded() here reset todayVisits to empty before
                // loadTodayVisitsInternal re-fetched them, which made the
                // home card flash: trips → empty → skeleton → trips. The
                // copy keeps the current trips on screen until the fresh
                // ones land.
                //
                // When NEITHER attendance call answered, keep what we already
                // had. Writing `false` here is what made Home show "Clock In
                // First" to a staff member who was clocked in: one failed
                // refresh silently downgraded them, while the Attendance tab
                // (a different call) still showed the open session. A transient
                // failure must not change what the app believes about
                // attendance — same rule the visit list already follows above.
                val loaded = (cachedState ?: HomeUiState.Loaded()).copy(
                    hasOpenSession = if (attendanceKnown) hasOpen else (cachedState?.hasOpenSession ?: false),
                    hasOpenSessionNow = if (attendanceKnown) openNow else (cachedState?.hasOpenSessionNow ?: false),
                    completedMinutes = if (attendanceKnown) completedMin else (cachedState?.completedMinutes ?: 0),
                    openSessionStartMillis = if (attendanceKnown) openSessionStartMillis else (cachedState?.openSessionStartMillis ?: 0L),
                    firstPunchInMillis = if (attendanceKnown) firstPunchInMillis else (cachedState?.firstPunchInMillis ?: 0L),
                    totalMinutes = if (attendanceKnown) totalMin else (cachedState?.totalMinutes ?: 0),
                    sessions = if (attendanceKnown) sessions else (cachedState?.sessions ?: sessions),
                    isPunching = punchSubmission.isActive,
                )
                cachedState = loaded
                _uiState.value = loaded

                coroutineScope {
                    // Monthly tiles must not delay attendance or today's trips.
                    launch {
                        val monthly = monthRead.await()
                        if (generation == homeLoadGeneration && monthly?.success == true) {
                            // Today's attendance remains provisional until the day closes.
                            val days = monthly.records.count { r -> r.date != today &&
                                (r.approvedAttendance == "present" || r.status == "auto-approved" || r.status == "approved") }
                            (_uiState.value as? HomeUiState.Loaded)?.copy(daysPresent = days)?.let {
                                cachedState = it
                                _uiState.value = it
                            }
                        }
                    }
                    launch {
                        val usage = permissionRead.await()
                        if (generation == homeLoadGeneration && usage?.success == true) {
                            usage.remainingHours?.let { remaining ->
                                (_uiState.value as? HomeUiState.Loaded)?.copy(permissionsLeftHrs = remaining)?.let {
                                    cachedState = it
                                    _uiState.value = it
                                }
                            }
                        }
                    }
                    val bootstrap = context?.let {
                        launch {
                            runCatching {
                                // The dashboard reloads right after a punch; asking for
                                // consent here put the consent screen on top of the
                                // clock-in. MainActivity asks at app open instead.
                                GeoTrackBootstrapSync.sync(it, allowPromptConsent = false, api = geoApi)
                            }
                        }
                    }
                    loadTodayVisitsInternal(bearerToken, context)
                    bootstrap?.join()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (generation == homeLoadGeneration) _uiState.value = HomeUiState.Error(e.message ?: "Failed to load")
            }
        }
    }

    fun punch(context: Context, bearerToken: String, lat: Double?, lng: Double?, photoFile: File?) {
        val current = cachedState ?: return
        if (!punchSubmission.tryBegin()) return
        val isPunchIn = !current.hasOpenSession

        // Show loading
        setPunching(true)

        viewModelScope.launch {
            // Capture the REAL tap time up front. Everything below (photo upload,
            // geocode, the punch call) can be slowed by a weak network; sending
            // this device time means the punch is recorded at the moment the
            // staff tapped, not when the server finally receives it.
            val punchIso = isoNow()
            // Resolved BEFORE the try so the offline branch can carry it too.
            // Geocoding is on-device and does not need the network, and a
            // queued punch that reaches the web without an address reads as a
            // punch from nowhere.
            var address: String? = null
            var punchRecorded = false
            try {
                address = reverseGeocode(context, lat, lng)
                // Step 1: Upload the selfie. A punch is NEVER recorded without
                // the selfie the staff took: this used to punch with photo=null
                // whenever the upload failed, so attendance landed on the web
                // with time and GPS but no photo (seen on 15 Sep while uploads
                // were failing with "Session could not be verified").
                var storageId: String? = null
                if (photoFile != null && photoFile.exists()) {
                    val upload = uploadPhoto(bearerToken, photoFile)
                    currentCoroutineContext().ensureActive()
                    storageId = upload.storageId?.takeIf { it.isNotBlank() }
                    if (storageId == null) {
                        if (AttendanceFailure.uploadFailure(upload) == AttendanceFailure.Offline) {
                            // Unreachable: the catch below queues the punch WITH
                            // its selfie and the real tap time.
                            throw java.io.IOException(upload.errorMessage ?: "Selfie upload failed")
                        }
                        setPunching(false)
                        _punchEvent.emit(
                            PunchEvent.Error(
                                "Failed to upload selfie." +
                                    " ${AttendanceFailure.serverMessage(upload.errorMessage)}" +
                                    " Please try again.",
                            ),
                        )
                        return@launch
                    }
                }

                // Step 2: Call punch API. The address was resolved above.
                val request = PunchRequest(
                    latitude = lat,
                    longitude = lng,
                    address = address,
                    photo = storageId,
                    deviceId = SessionManager(context).trackingDeviceId,
                    source = "mobile",
                    clientPunchTime = punchIso,
                )

                val response = if (isPunchIn) {
                    api.punchIn(bearerToken, request)
                } else {
                    api.punchOut(bearerToken, request)
                }

                if (response.success) {
                    punchRecorded = true
                    // We're online — flush any punches that were queued offline
                    // on an earlier attempt so they don't linger.
                    PunchSyncWorker.enqueue(context)
                    _punchEvent.emit(PunchEvent.Success(if (isPunchIn) "Punched In!" else "Punched Out!"))
                    GeoTrackBootstrapSync.onPunchRecorded(
                        context = context,
                        punchedIn = isPunchIn,
                        contextId = response.attendanceId,
                        occurredAt = parseMillis(punchIso),
                        lat = lat,
                        lng = lng,
                        api = geoApi,
                    )
                    if (isPunchIn) {
                        loadTodayVisits(bearerToken)
                    }

                    // Reload data to refresh state
                    loadHomeData(bearerToken, context)
                } else {
                    setPunching(false)
                    val message = AttendanceFailure.serverMessage(response.error)
                    if (!reportAlreadyRecorded(message, bearerToken, context)) {
                        _punchEvent.emit(PunchEvent.Error(message))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                // Tracking failures after acceptance must never replay the punch.
                if (punchRecorded) {
                    loadHomeData(bearerToken, context)
                    return@launch
                }
                val failure = AttendanceFailure.route(e)
                if (failure is AttendanceFailure.Rejected) {
                    if (!reportAlreadyRecorded(failure.message, bearerToken, context)) {
                        _punchEvent.emit(PunchEvent.Error(failure.message))
                    }
                    return@launch
                }
                val queued = enqueueOfflinePunch(
                    context, isPunchIn, punchIso, lat, lng, photoFile, address,
                )
                setPunching(false)
                if (queued) {
                    PunchSyncWorker.enqueue(context)
                    _punchEvent.emit(
                        PunchEvent.Success(
                            if (isPunchIn) "Punched in offline — will sync when online"
                            else "Punched out offline — will sync when online"
                        )
                    )
                } else {
                    _punchEvent.emit(PunchEvent.Error(AttendanceFailure.UNCONFIRMED))
                }
            } finally {
                punchSubmission.finish()
                setPunching(false)
            }
        }
    }

    /**
     * The server refused the punch because it is already in place (clocked in
     * or out elsewhere meanwhile, or a stale button). Reload Home, which also
     * syncs tracking with the real session, and report it as information.
     * Returns false for any other rejection.
     */
    private suspend fun reportAlreadyRecorded(message: String, bearerToken: String, context: Context): Boolean {
        val already = AttendanceFailure.alreadyRecorded(message) ?: return false
        _punchEvent.emit(PunchEvent.Info(already.message))
        loadHomeData(bearerToken, context)
        return true
    }

    private fun setPunching(active: Boolean) {
        val latest = _uiState.value as? HomeUiState.Loaded ?: cachedState ?: return
        latest.copy(isPunching = active).let {
            cachedState = it
            _uiState.value = it
        }
    }

    /** ISO-8601 device time with UTC offset (e.g. 2026-08-11T09:00:00.123+05:30);
     *  the backend parses this and records it as the punch time. */
    private fun isoNow(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())

    /** Persist a failed punch to the offline queue (with its photo copied to a
     *  stable location so it survives until sync). Returns true when queued. */
    /**
     * Queue a punch the network refused, via the SHARED queue.
     *
     * This used to be a private copy of OfflinePunchQueue.enqueue, which is the
     * exact drift that helper exists to prevent - and it had already drifted:
     * the copy stored the raw camera selfie while the shared one now compresses
     * it, and the copy always sent a null address.
     */
    private suspend fun enqueueOfflinePunch(
        context: Context,
        isPunchIn: Boolean,
        punchIso: String,
        lat: Double?,
        lng: Double?,
        photoFile: File?,
        address: String? = null,
    ): Boolean = OfflinePunchQueue.enqueue(
        context = context,
        isPunchIn = isPunchIn,
        punchIso = punchIso,
        latitude = lat,
        longitude = lng,
        photoFile = photoFile,
        address = address,
    )

    // ── Trip / Visit Selection ──

    private suspend fun loadTodayVisitsInternal(bearerToken: String, context: Context? = null) {
        _isVisitsLoading.value = true
        try {
            val session = context?.let { SessionManager(it) }
            val isDriverMode = session?.isDriverMode == true
            val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
            val shouldProbeDriverTrips = isDriverMode ||
                session?.fleetDriverByBackend != true

          coroutineScope {
            // Fire every independent fetch CONCURRENTLY. These used to be
            // awaited one after another — 3+ sequential network round-trips
            // — which is what made the trip list sit on a skeleton for so
            // long. The merging below is purely local, so only the network
            // calls need to overlap; wall-clock now ≈ the slowest single
            // call instead of their sum.
            val visitsDeferred = async {
                runCatching { geoApi.getTodayVisits(bearerToken, todayStr) }.getOrNull()
            }
            // Wrapped in runCatching so a failure resolves to a Result
            // (never throws inside the async) — that keeps a failed CP /
            // driver fetch from cancelling the sibling fetches in this
            // scope. We re-throw via getOrThrow() at the call site so the
            // existing per-section try/catch handles it exactly as before.
            val cpDeferred = if (!isDriverMode) async {
                runCatching {
                    geoApi.getMyMarketingCpVisits(
                        bearerToken,
                        fromDate = null,
                        toDate = null,
                        limit = HOME_CP_MERGE_LIMIT,
                    )
                }
            } else null
            val driverDeferred = if (shouldProbeDriverTrips) async {
                runCatching { geoApi.getMmsFleetDriverTrips(bearerToken) }
            } else null

            // Assigned places are no longer fetched here: no Home view reads
            // them, and the query (last 200 field visits + each place) cost the
            // server up to ~400 reads per refresh, failing under load with "too
            // many system operations" (HTTP 500, 15 s).
            val places = emptyList<AssignedPlace>()

            // Load today's scheduled visits from the legacy fieldVisits
            // pipeline (rows that already have a fieldVisits child).
            val legacyVisits = visitsDeferred.await()?.data
                ?.filter { it.status != "cancelled" } ?: emptyList()
            Log.d(TAG, "Today visits (legacy fieldVisits): ${legacyVisits.size}")

            // Merge: CP visits assigned to me that may not have spawned
            // a fieldVisits row yet. We capture each step's result so the
            // empty-state Toast can tell the user exactly what came back
            // (server returned nothing vs returned N but filter dropped
            // all of them vs threw an exception).
            val merged = mutableListOf<TodayVisit>()
            merged.addAll(legacyVisits)
            var cpFetched: Int = -1            // -1 = never returned; 0+ = real count
            var cpKept: Int = 0
            var cpError: String? = null
            if (!isDriverMode) {
                try {
                    val cpResp = cpDeferred!!.await().getOrThrow()
                    Log.d(
                        TAG,
                        "CP merge: success=${cpResp.success} total=${cpResp.safeVisits.size} " +
                            "error=${cpResp.error}",
                    )
                    if (cpResp.success) {
                        cpFetched = cpResp.safeVisits.size
                        // Keep every actionable CP visit the server returned. We deliberately do NOT
                        // filter by scheduledDate here: the previous
                        // today-only / today-or-overdue clamps dropped
                        // every visit on the test backend because they
                        // were all dated for future days. The trip card's
                        // own status pill ("Start", "Enroute", "Reaching",
                        // "Complete") tells the user where each visit is
                        // in its lifecycle; the date is just metadata.
                        // Only "cancelled" and "completed" are hard
                        // exclusions — cancelled visits aren't actionable,
                        // and completed ones already lived their day.
                        val authoritativeCpIds = mutableSetOf<String>()
                        val extras = cpResp.safeVisits.mapNotNull { detail ->
                            val id = detail.id ?: return@mapNotNull null
                            val mapped = detail.toTodayVisitOrNull(session?.staffId)
                            val status = mapped?.status
                                ?.trim()
                                ?.lowercase(Locale.getDefault())
                                ?: detail.status?.trim()?.lowercase(Locale.getDefault())
                            if (isHiddenFromTodayTrips(status)) {
                                // The parent CP is authoritative. Remove any stale legacy
                                // field-visit card that still says Start/Enroute, but do not
                                // add terminal work back to Today's actionable list.
                                authoritativeCpIds += id
                                return@mapNotNull null
                            }
                            if (mapped != null) authoritativeCpIds += id
                            mapped
                        }
                        // `/today-visits` can trail the CP parent after completion or
                        // cancellation. Replace its duplicate instead of discarding the
                        // newer CP row; otherwise terminal visits resurrect as Start/Enroute.
                        merged.removeAll { legacy ->
                            legacy.clientPlaceVisitId?.let(authoritativeCpIds::contains) == true
                        }
                        cpKept = extras.size
                        Log.d(TAG, "Today visits (CP merge): +${extras.size}")
                        merged.addAll(extras)
                    } else {
                        cpError = cpResp.error ?: "success=false"
                    }
                } catch (e: Exception) {
                    cpError = e.message ?: e.javaClass.simpleName
                    Log.w(TAG, "CP visit merge failed: ${e.message}")
                }
            } else {
                Log.d(TAG, "CP merge skipped for driver mode")
            }

            // Speculatively probe driver-trips even when the cached
            // isDriverMode flag is false. The backend's gate is
            // authoritative; if it returns success, this account IS a
            // driver per the backend (a designation-or-fleetDrivers
            // match) and we should both show the trips AND persist the
            // backend-driver flag so subsequent navigation lights up
            // the driver UI immediately. Skips the probe only when we
            // already know the account is a driver — saves the round
            // trip on every refresh for confirmed drivers and avoids
            // it entirely for clearly-non-driver flows after the first
            // miss.
            if (shouldProbeDriverTrips) {
                // Reset before re-attempting so the surfaced banner
                // doesn't go stale on a refresh that now succeeds.
                _driverTripsError.value = null
                try {
                    val driverResp = driverDeferred!!.await().getOrThrow()
                    val notDriver =
                        driverResp.diagnostics?.notDriver == true ||
                            driverResp.diagnostics?.reason == "staff_not_driver"
                    // Persist the backend's verdict so the rest of the
                    // app (SessionManager.isDriverMode) reflects it on
                    // the very next access, without waiting for a
                    // logout/login cycle.
                    if (session != null) {
                        session.fleetDriverByBackend = driverResp.success && !notDriver
                    }
                    if (notDriver) {
                        _driverTripsError.value = null
                    } else if (driverResp.success) {
                        val existingIds = merged.map { it.id }.toHashSet()
                        val driverTrips = driverResp.trips
                            .mapNotNull { it.toTodayVisitOrNull() }
                            .filter { it.id !in existingIds }
                        Log.d(
                            TAG,
                            "MMS fleet driver trips: server=${driverResp.trips.size} " +
                                "kept=${driverTrips.size}",
                        )
                        if (driverTrips.isNotEmpty()) {
                            merged.addAll(driverTrips)
                        } else if (driverResp.trips.isEmpty()) {
                            // Endpoint authorised the driver but returned zero
                            // rows. Several filters can cause that, so prefer
                            // the server's own account of which one did —
                            // falling back to the generic phone-mismatch hint
                            // against a backend that doesn't send diagnostics.
                            _driverTripsError.value =
                                driverResp.diagnostics?.summary()
                                    ?: ("No fleet trips found for your phone. " +
                                        "Make sure the dispatcher assigned the vehicle " +
                                        "to this driver's phone number.")
                        }
                    } else {
                        val msg = driverResp.error ?: "Unknown error"
                        Log.w(TAG, "MMS fleet driver trips failed: $msg")
                        _driverTripsError.value =
                            "Driver trips couldn't load: $msg"
                    }
                } catch (e: Exception) {
                    val msg = e.message ?: e.javaClass.simpleName
                    Log.w(TAG, "MMS fleet driver trips failed: $msg")
                    _driverTripsError.value = "Driver trips couldn't load: $msg"
                }
            }

            // Push completed trips to the bottom of every category-
            // agnostic list, then sort the rest newest-first so a
            // freshly-fixed SV-cum-CP lands at the top of Today's Trip
            // instead of getting pushed below older legacy fieldVisits
            // rows. The completed-last primary key keeps actionable
            // work (Enroute, Ready, Upcoming) above the day's history
            // on the Home dashboard and the My Trips "All" tab; the
            // explicit "Completed" filter tab still surfaces them
            // because it filters by status, not position. Falls back
            // to scheduled start time and then id for stability when
            // creationTime is missing on either side.
            val completedStatuses = setOf("completed", "complete", "done", "closed")
            val sortedMerged = merged.sortedWith(
                compareBy<TodayVisit> {
                    if (it.status.lowercase(Locale.getDefault()) in completedStatuses) 1 else 0
                }
                    .thenByDescending { it.creationTime ?: 0.0 }
                    .thenByDescending { it.scheduledStartTime ?: "" }
                    .thenBy { it.id }
            )
            // Seed a default Loaded state when nothing has populated the
            // dashboard yet (My Trips opened before Home). Previously this
            // returned early when cachedState was null, so a visits-only
            // load never emitted — the list could never appear without a
            // prior full home load.
            val current = cachedState ?: HomeUiState.Loaded()
            val updated = current.copy(
                todayVisits = sortedMerged,
                assignedPlaces = places,
                activeVisitId = sortedMerged.firstOrNull { it.status == "in-progress" }?.id,
            )
            cachedState = updated
            _uiState.value = updated
            // (Diagnostic Home-empty toast removed — it was firing after
            // legitimate flows like rejecting an SV-via-CP when the list
            // naturally went to zero, looking like a bug to the user.
            // The same counts are still useful for debugging, so we keep
            // a logcat trace instead of pinging the UI.)
            if (merged.isEmpty()) {
                val parts = mutableListOf(
                    "legacy=${legacyVisits.size}",
                    "places=${places.size}",
                    "cpFetched=$cpFetched",
                    "cpKept=$cpKept",
                )
                if (cpError != null) parts += "cpError=$cpError"
                android.util.Log.i(
                    "HomeViewModel",
                    "Home empty: ${parts.joinToString(", ")}",
                )
            }
          } // end coroutineScope — parallel fetches + local merge
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load visits/places: ${e.message}", e)
            _punchEvent.emit(
                PunchEvent.Error("Home load error: ${e.message ?: "unknown"}"),
            )
        } finally {
            _isVisitsLoading.value = false
        }
    }

    /**
     * Map a marketing-side CpVisitDetail row onto the legacy TodayVisit
     * shape the home card already knows how to render. Returns null
     * (skips the row) if the CP visit is too sparse to produce a
     * usable card — we need an id, a clientPlaceId proxy, and at
     * minimum a scheduledDate.
     */
    private fun com.manjugroups.m_connect.network.CpVisitDetail.toTodayVisitOrNull(
        currentStaffId: String?,
    ): TodayVisit? {
        val cpId = this.id ?: return null
        val scheduled = this.scheduledDate ?: return null
        val actorParticipant = this.joint.participantFor(currentStaffId)
        val actorFieldVisitId = com.manjugroups.m_connect.ui.marketing.resolveCpFieldVisitId(
            cpVisitId = cpId,
            parentFieldVisitId = this.fieldVisitId,
            joint = this.joint,
            currentStaffId = currentStaffId,
        )
        // We use the CP visit id as the row id because the server-side
        // resolver added earlier accepts either a fieldVisits id or a
        // clientPlaceVisits id on startVisit / OTP / completeVisit. That
        // keeps this merge minimal — no extra lookups to find the
        // companion fieldVisits id when one exists.
        //
        // Status precedence, shared with the CP Visits list so the two screens
        // can never disagree: while the trip is live the fieldVisits row is
        // authoritative (only it tracks "arrived", so the user isn't dropped
        // back on "Start Trip" after verifying arrival), but a TERMINAL CP
        // status wins over it. Home previously always preferred the trip row,
        // so a completed CP whose field visit was left open showed as Enroute
        // with a Start action and never closed.
        val effectiveStatus = com.manjugroups.m_connect.ui.marketing
            .resolveParticipantCpEffectiveStatus(
                this.effectiveStatus,
                this.status,
                this.fieldVisit?.status,
                this.joint,
                currentStaffId,
                cpCompletedAt = this.completedAt,
                fieldVisitCompletedAt = this.fieldVisit?.completedAt,
                arrivalOtpVerifiedAt = this.arrivalProof?.otpVerifiedAt,
                parentFieldVisitId = this.fieldVisitId,
            )
        val displayDate = resolveCpActivityDate(
            scheduledDate = scheduled,
            serverActivityDate = this.activityDate,
            cpCompletedAt = this.completedAt,
            fieldVisitCompletedAt = this.fieldVisit?.completedAt,
            participantStartedAt = actorParticipant?.startedAt,
            fieldVisitStartedAt = this.fieldVisit?.startedAt,
        )
        // Detect "this CP was an SV-fix routed through CP first" using
        // the same three signals the outcome sheet uses for its locked
        // mode. Any one of these is enough: an explicit proposed SV
        // payload (the web's `same_area` create path writes it), the
        // lead being flagged sv_fixed by an upstream convert step, or
        // party data (expectedAttendeeCount / attendees / food /
        // vehicle) which only the SV-fix create path attaches.
        val proposedHasFields = this.proposedSiteVisit?.let { p ->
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
        val leadFlaggedSvFixed = this.lead?.followUpStatus
            ?.lowercase(Locale.getDefault())
            ?.let { s -> s == "sv_fixed" || s.contains("sv_fixed") || s.contains("sv-fixed") }
            ?: false
        val hasSvFixParty = (this.expectedAttendeeCount ?: 0) > 0 ||
            (this.attendees?.isNotEmpty() == true) ||
            !this.foodPreferences.isNullOrBlank() ||
            !this.vehiclePreference.isNullOrBlank()
        // The explicit cpType is the authoritative signal: a CP created via the
        // web "Create CP Visit" modal with CP Type = SV cum CP carries
        // cpType="sv_cum_cp" but NO proposedSiteVisit / lead-flag / party data,
        // so the softer heuristics below miss it — and it was wrongly treated as
        // a direct CP, recording a plain "Interested" outcome that never
        // materialised the Site Visit (#805). Classify off cpType first.
        val isSvCumCpType = this.cpType?.trim()?.lowercase(Locale.US) == "sv_cum_cp"
        val category = if (isSvCumCpType || proposedHasFields || leadFlaggedSvFixed || hasSvFixParty) {
            "sv_cum_cp"
        } else {
            "direct_cp"
        }
        val resolvedClientName = preferredCpClientName()
        val phoneLabel = preferredCpClientPhone()
        val displayName = resolvedClientName
            ?: phoneLabel
            ?: "CP visit"
        return TodayVisit(
            id = actorFieldVisitId,
            clientPlaceId = this.clientPlaceId ?: cpId,
            scheduledDate = displayDate,
            status = effectiveStatus,
            visitCategory = category,
            placeName = displayName,
            placeAddress = this.clientPlace?.address
                ?: this.clientPlace?.formattedAddress,
            placeLat = this.clientPlace?.lat,
            placeLng = this.clientPlace?.lng,
            tripType = "client_place",
            clientPlaceVisitId = cpId,
            joint = this.joint,
            leadName = resolvedClientName,
            leadPhone = phoneLabel,
            scheduledStartTime = this.scheduledTime,
            bdoName = this.assignedStaff?.name?.takeIf { it.isNotBlank() },
            bdoStaffId = this.assignedStaffId,
            lmoName = this.telecaller?.name?.takeIf { it.isNotBlank() }
                ?: this.telecaller?.staffName?.takeIf { it.isNotBlank() },
            lmoStaffId = this.telecallerStaffId,
            // CpVisitDetail.createdAt is the same monotonic ms value
            // Convex uses for `_creationTime` (the createCpVisitRows
            // mutation seeds it from Date.now() at insert). Forwarding
            // it lets the Home sort treat legacy and CP-merge rows the
            // same way — newest first.
            creationTime = this.createdAt?.toDouble(),
            // Mirror the cpVisit sub-object the legacy fieldVisits-
            // enriched path already populates. Without this the CP-
            // merge rows show up on Home with cpVisit=null, which
            // means the Type cell reads "Direct CP" and the trip flow
            // can't branch into gift_distribution / old_client /
            // collection_cp on arrival — the booking-outcome sheet
            // opens for every CP regardless of type. Carrying these
            // fields aligns the merged shape with what
            // enrichFieldVisitForMobile already returns server-side.
            cpVisit = com.manjugroups.m_connect.network.CpVisitState(
                clientMet = this.clientMet,
                clientMetAt = this.clientMetAt,
                clientNoShowReason = this.clientNoShowReason,
                outcome = com.manjugroups.m_connect.ui.marketing.confirmedCpOutcome(
                    this.status, this.outcome, this.convertedSiteVisitId, this.convertedBookingId,
                ),
                postponeReasons = this.postponeReasons,
                cpType = this.cpType,
                jointCpCategory = this.jointCpCategory,
            ),
        )
    }

    private fun String?.asClientNameOrNull(): String? {
        val value = this?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val compact = value.filterNot { it.isWhitespace() || it == '+' || it == '-' || it == '(' || it == ')' }
        val digitCount = value.count { it.isDigit() }
        val phoneLike = digitCount >= 8 && compact.all { it.isDigit() }
        return value.takeUnless { phoneLike }
    }

    private fun MmsFleetDriverTrip.toTodayVisitOrNull(): TodayVisit? {
        val tripId = this.id ?: return null
        val scheduled = this.scheduledDate ?: return null
        // canOperateToday is a "can the driver hit Start now" flag —
        // backend sets it false when the trip's scheduledDate isn't
        // today (e.g. trip is for tomorrow). It is NOT a visibility
        // flag. Dropping the row here meant a driver assigned to a
        // trip dated for tomorrow saw an empty My Trips screen, even
        // though both the dispatcher and the staff knew the trip
        // existed. We now keep every row; the card's status pill /
        // action button reflects whether the trip is actionable.
        val status = when (this.phase?.lowercase(Locale.getDefault())) {
            "completed" -> "completed"
            "on_site" -> "on_site"
            // Return leg: still an in-flight trip. Without this it would
            // fall through to "scheduled" and the card would offer
            // "Start Trip" on a trip already under way.
            "picked_from_site" -> "picked_from_site"
            "in_progress" -> "in-progress"
            else -> "scheduled"
        }
        val title = this.project?.name
            ?: this.vehicle?.vehicleNumber
            ?: "Driver trip"
        return TodayVisit(
            id = tripId,
            clientPlaceId = this.project?.id ?: tripId,
            scheduledDate = scheduled,
            status = status,
            mobileStatus = status,
            placeName = title,
            placeAddress = this.pickupAddress,
            placeType = "project",
            tripType = "site_visit",
            visitCategory = "site_visit",
            scheduledStartTime = this.scheduledTime ?: this.pickupTime,
            travelMode = "cab",
            vehicleAssigned = true,
        )
    }

    /**
     * Loads ONLY today's visits — no attendance / permission / month
     * stats. Used by My Trips, which shows trips and nothing else, so it
     * shouldn't pay for the full home-dashboard load (four sequential
     * attendance/permission calls + a GeoTrack sync) before the trip list
     * can fill in. `context` is required for driver detection + the fleet
     * driver-trips probe.
     */
    fun loadTodayVisits(bearerToken: String, context: Context? = null) {
        viewModelScope.launch { loadTodayVisitsInternal(bearerToken, context) }
    }

    /**
     * Same reload as [loadTodayVisits], but the caller can wait for it: the
     * returned job completes once the new list is in [uiState]. It runs in
     * the view model, so leaving the screen does not cancel the reload.
     */
    fun reloadTodayVisitsAsync(bearerToken: String, context: Context? = null): Deferred<Unit> =
        viewModelScope.async { loadTodayVisitsInternal(bearerToken, context) }

    fun startVisit(context: Context, bearerToken: String, visitId: String, lat: Double?, lng: Double?) {
        viewModelScope.launch {
            try {
                val current = cachedState
                if (current?.hasOpenSessionNow != true) {
                    _punchEvent.emit(PunchEvent.Error("Please clock in before starting a trip."))
                    return@launch
                }
                geoApi.startVisit(bearerToken, StartVisitRequest(visitId, lat, lng))
                GeoTrackBootstrapSync.sync(context, api = geoApi)
                _punchEvent.emit(PunchEvent.Success("Visit started!"))
                setVisitNotification(context, cachedState?.todayVisits?.firstOrNull { it.id == visitId }, null)
                val latest = cachedState ?: return@launch
                val updated = latest.copy(
                    showTripSelector = false,
                    activeVisitId = visitId
                )
                cachedState = updated
                _uiState.value = updated
                // Reload visits to show updated status
                loadTodayVisitsInternal(bearerToken)
            } catch (e: Exception) {
                _punchEvent.emit(PunchEvent.Error("Failed to start visit: ${e.message}"))
                // Reload to reset button states
                loadTodayVisitsInternal(bearerToken)
            }
        }
    }

    fun completeVisit(context: Context, bearerToken: String, visitId: String, lat: Double?, lng: Double?) {
        viewModelScope.launch {
            try {
                val completion = geoApi.completeVisit(
                    bearerToken,
                    CompleteVisitRequest(visitId, lat, lng),
                )
                check(completion.success) {
                    completion.error ?: "Visit completion was rejected"
                }
                GeoTrackBootstrapSync.sync(context, api = geoApi)
                _punchEvent.emit(PunchEvent.Success("Visit completed!"))
                // Visit over → drop the field-activity so the tracking
                // notification falls back to its neutral shift line.
                SessionManager(context).clearFieldActivity()
                com.manjugroups.m_connect.geotrack.service.TrackingNotification.refresh(context)
                val current = cachedState ?: return@launch
                val updated = current.copy(activeVisitId = null)
                cachedState = updated
                _uiState.value = updated
                // Reload visits
                loadTodayVisits(bearerToken)
            } catch (e: Exception) {
                _punchEvent.emit(PunchEvent.Error("Failed to complete visit: ${e.message}"))
            }
        }
    }

    fun startTripToPlace(context: Context, bearerToken: String, placeId: String, placeName: String, lat: Double?, lng: Double?) {
        viewModelScope.launch {
            try {
                if (cachedState?.hasOpenSessionNow != true) {
                    _punchEvent.emit(PunchEvent.Error("Please clock in before starting a trip."))
                    return@launch
                }
                // Create a visit for today and immediately start it
                val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
                val createResp = geoApi.createVisit(bearerToken, com.manjugroups.m_connect.network.CreateVisitRequest(
                    clientPlaceId = placeId,
                    scheduledDate = todayStr,
                    notes = "Ad-hoc trip started from mobile"
                ))
                if (createResp.success && createResp.visitId != null) {
                    // Start the visit
                    geoApi.startVisit(bearerToken, StartVisitRequest(createResp.visitId, lat, lng))
                    GeoTrackBootstrapSync.sync(context, api = geoApi)
                    _punchEvent.emit(PunchEvent.Success("Trip to $placeName started!"))
                    setVisitNotification(
                        context,
                        cachedState?.todayVisits?.firstOrNull { it.id == createResp.visitId },
                        placeName,
                    )
                    val current = cachedState ?: return@launch
                    val updated = current.copy(activeVisitId = createResp.visitId)
                    cachedState = updated
                    _uiState.value = updated
                    // Reload to get updated visit list
                    loadTodayVisitsInternal(bearerToken)
                } else {
                    _punchEvent.emit(PunchEvent.Error(createResp.error ?: "Failed to create visit"))
                }
            } catch (e: Exception) {
                _punchEvent.emit(PunchEvent.Error("Failed to start trip: ${e.message}"))
            }
        }
    }

    /**
     * Point the GeoTrack notification at the visit the staff just started.
     * SV vs CP is read from [TodayVisit.visitCategory]; the place name (or a
     * fallback for ad-hoc trips not yet in the list) becomes the subtitle.
     * The live elapsed timer runs from now.
     */
    private fun setVisitNotification(context: Context, visit: TodayVisit?, fallbackName: String?) {
        val isSv = visit?.visitCategory == "site_visit"
        val kind = if (isSv) "sv" else "cp"
        val name = visit?.placeName?.takeIf { it.isNotBlank() } ?: fallbackName
        val title = (if (isSv) "Site Visit" else "Client Visit") + (name?.let { " · $it" } ?: "")
        SessionManager(context).setFieldActivity(
            kind = kind,
            title = title,
            sub = visit?.placeAddress,
            startMs = System.currentTimeMillis(),
            // The field visit this trip is tracking. GeoTrack telemetry is
            // stamped with it so the backend can attribute the trip's points
            // — and therefore its distance — to this visit.
            refId = visit?.id,
        )
        com.manjugroups.m_connect.geotrack.service.TrackingNotification.refresh(context)
    }

    fun dismissTripSelector() {
        val current = cachedState ?: return
        cachedState = current.copy(showTripSelector = false)
        _uiState.value = cachedState!!
    }

    private suspend fun reverseGeocode(context: Context, lat: Double?, lng: Double?): String? {
        if (lat == null || lng == null) return null
        if (!Geocoder.isPresent()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                @Suppress("DEPRECATION")
                val results = Geocoder(context, Locale.getDefault())
                    .getFromLocation(lat, lng, 1)
                results?.firstOrNull()?.let { addr ->
                    (0..addr.maxAddressLineIndex)
                        .mapNotNull { addr.getAddressLine(it) }
                        .joinToString(", ")
                        .takeIf { it.isNotBlank() }
                }
            }.getOrNull()
        }
    }

    private suspend fun uploadPhoto(bearerToken: String, file: File): StorageUploader.Result {
        // Retries transient failures; punch selfies from field locations
        // regularly hit flaky networks and a single attempt loses the punch.
        return StorageUploader.upload(
            api,
            bearerToken,
            file,
            purpose = com.manjugroups.m_connect.network.MobileStoragePurpose.ATTENDANCE_PHOTO,
        )
    }

    /** Parse ISO timestamp like "2026-04-08T14:40:10+05:30" to display format "02:40 PM" */
    private fun parseTime(iso: String, outFmt: SimpleDateFormat): String {
        return try {
            outFmt.format(Date(parseMillis(iso)))
        } catch (_: Exception) { iso }
    }

    /** Parse ISO timestamp to epoch millis — handles +05:30 offset correctly */
    private fun parseMillis(iso: String): Long {
        // Try XXX pattern first (handles +05:30)
        for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX")) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
                return fmt.parse(iso)?.time ?: continue
            } catch (_: Exception) { /* try next */ }
        }
        // Fallback: manually extract offset and compute
        try {
            val offsetRegex = Regex("([+-])(\\d{2}):(\\d{2})$")
            val match = offsetRegex.find(iso)
            if (match != null) {
                val sign = if (match.groupValues[1] == "+") -1 else 1
                val offsetH = match.groupValues[2].toInt()
                val offsetM = match.groupValues[3].toInt()
                val offsetMs = (offsetH * 3600 + offsetM * 60) * 1000L * sign
                val bare = iso.substring(0, match.range.first)
                val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
                fmt.timeZone = TimeZone.getTimeZone("UTC")
                val date = fmt.parse(bare) ?: return 0L
                return date.time + offsetMs
            }
            // No offset — treat as IST
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("Asia/Kolkata")
            return fmt.parse(iso.substringBefore("Z"))?.time ?: 0L
        } catch (_: Exception) { return 0L }
    }
}
