package com.manjugroups.m_connect.ui.hr

import com.manjugroups.m_connect.network.AttendanceReads
import com.manjugroups.m_connect.attendance.AttendanceTiming
import com.manjugroups.m_connect.network.IssueReporter
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manjugroups.m_connect.attendance.AttendanceFailure
import com.manjugroups.m_connect.attendance.AttendanceSubmissionGate
import com.manjugroups.m_connect.attendance.OfflinePunchQueue
import com.manjugroups.m_connect.attendance.PunchSyncWorker
import com.manjugroups.m_connect.attendance.recordedPunchMatches
import com.manjugroups.m_connect.attendance.pendingPunchDay
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.geotrack.AttendanceTrackingGate
import com.manjugroups.m_connect.geotrack.GeoTrackBootstrapSync
import com.manjugroups.m_connect.geotrack.data.GeoTrackDatabase
import com.manjugroups.m_connect.ui.common.LocalCache
import com.manjugroups.m_connect.geotrack.service.GeoTrackService
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.PunchRequest
import com.manjugroups.m_connect.network.SessionData
import com.manjugroups.m_connect.network.StorageUploader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class AttendanceFlowState(
    val isLoading: Boolean = false,
    val isSubmitting: Boolean = false,
    /** True once authoritative attendance has been fetched from the server
     *  at least once. Distinguishes the initial/default state (nothing
     *  loaded yet, every flag still at its default) from a genuine "not
     *  clocked in" server result. UI must not act destructively on the
     *  empty default — e.g. wiping a persisted on-duty session before we
     *  actually know today's clock state, which lost the on-duty trip on
     *  every cold start / relaunch. */
    val hasLoaded: Boolean = false,
    /** True only while an open session exists right now. Drives the live
     *  ticker and the blue "You're Clocked In" / "Clocked Out" header on
     *  the Attendance tab. Flips back to false after every clock-out. */
    val isClockedIn: Boolean = false,
    /** True for the rest of the day once the user has punched in at least
     *  once (whether the current session is open or already closed). Used
     *  by feature surfaces — CP cards, trip start, GeoTrack — that must
     *  not block work just because the user happens to be mid-break after
     *  a clock-out. Mirrors `AttendanceTrackingGate.isClockedInForToday`. */
    val hasClockedInToday: Boolean = false,
    /** True iff the person's MOST RECENT attendance event today is a *mobile*
     *  clock-out. The mobile button is the disabled "Clocked Out" only in this
     *  state; any later punch — including a biometric gate punch (in OR out) —
     *  becomes the latest event and re-enables "Clock Out". A biometric gate
     *  punch-out mid-day does NOT set this (only a mobile clock-out does), so
     *  it never stops tracking. */
    val clockedOutOnMobile: Boolean = false,
    val todayMinutes: Int = 0,
    val todayHours: String = "00:00 Hrs",
    val latestTotalHours: String = "00:00:00 hrs",
    val latestRange: String = "--",
    /** ISO timestamp of the first punch-in today, used to drive a live ticker. */
    val firstPunchInIso: String? = null,
    /** ISO timestamp of the most recent punch-out today. Surfaced on the
     *  attendance card so the operator sees both ends of today's session
     *  without scrolling into the history list below. */
    val lastPunchOutIso: String? = null,
    /** Sum of today's already-closed session minutes. While clocked-in we
     *  still tick `now - firstPunchIn` for live display, but on punch-out
     *  this becomes the source of truth. */
    val closedTodayMinutes: Int = 0,
    val payPeriodLabel: String = "",
    val payPeriodMinutes: Int = 0,
    val payPeriodHours: String = "00:00 Hrs",
    /** Today's punches came only from the gate (or HR), none from the app. */
    val startedAtGate: Boolean = false,
    /** A punch-in today has no punch-out yet (any source). */
    val hasOpenPunchNow: Boolean = false,
    val pendingPunchReview: String? = null,
)

enum class PunchMode {
    PUNCH_IN,
    PUNCH_OUT,
}

sealed interface AttendanceFlowEvent {
    data class Loading(val mode: PunchMode) : AttendanceFlowEvent
    /** The server confirmed the punch, or the offline queue durably saved it for sync. */
    data class Success(val mode: PunchMode, val message: String) : AttendanceFlowEvent
    /** Pre-flight validation error (no submission attempted). */
    data class Error(val mode: PunchMode, val message: String) : AttendanceFlowEvent
    /** Upload/submission was rejected or could not be confirmed or saved offline; no Success was emitted. */
    data class SubmissionFailed(val mode: PunchMode, val message: String) : AttendanceFlowEvent
    /** The server already has this punch (clocked in/out elsewhere meanwhile); not an error. */
    data class AlreadyRecorded(val mode: PunchMode, val message: String, val clockedIn: Boolean) : AttendanceFlowEvent
}

class AttendanceFlowViewModel(
    private val api: ApiService = ApiService.create(),
    private val geoApi: GeoTrackApi = GeoTrackApi.create(),
    private val uploadSelfie: suspend (String, File) -> StorageUploader.Result = { token, file ->
        StorageUploader.upload(
            api, token, file,
            purpose = com.manjugroups.m_connect.network.MobileStoragePurpose.ATTENDANCE_PHOTO,
        )
    },
) : ViewModel() {

    private val _uiState = MutableStateFlow(AttendanceFlowState())
    private val submission = AttendanceSubmissionGate()
    private val monthReads = InFlightRead<Triple<String, String, String>, com.manjugroups.m_connect.network.MyAttendanceResponse>()

    /**
     * The last punch the server confirmed, and when. For [CONFIRMED_PUNCH_GRACE_MS]
     * a refresh that has not caught up with it (the backend serves cached
     * attendance reads) must not flip the button back: on dev that showed
     * "Clock In" for ~20 s after a successful clock-in.
     */
    private var confirmedPunch: Pair<PunchMode, Long>? = null
    private var catchUpRefreshes = 0
    private var loadGeneration = 0L
    val uiState: StateFlow<AttendanceFlowState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<AttendanceFlowEvent>(extraBufferCapacity = 1)
    val events: SharedFlow<AttendanceFlowEvent> = _events

    fun loadTodayAttendance(token: String, context: Context? = null) {
        val appCtx = context?.applicationContext
        val generation = ++loadGeneration
        fun canPublish(): Boolean = generation == loadGeneration &&
            (appCtx == null || SessionManager(appCtx).bearerToken == token)
        viewModelScope.launch {
            if (!canPublish()) return@launch
            // Cache-first: on the very first load of a cold start, paint the
            // last-known-good status from disk immediately so an OFFLINE launch
            // shows the real clocked-in / present state instead of the empty
            // default (which read as "not clocked in" and, downstream, "absent").
            if (appCtx != null && !_uiState.value.hasLoaded) {
                val cached = readCachedTodayState(appCtx)
                val seeded = overlayPendingPunch(appCtx, cached ?: _uiState.value)
                if (cached != null || seeded.hasClockedInToday) {
                    _uiState.value = seeded.copy(isLoading = true)
                }
            }
            _uiState.update { it.copy(isLoading = true) }
            try {
                val sessionsRead = async {
                    try {
                        AttendanceReads.daySessions(api, token).takeIf { it.success }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
                val todayResp = AttendanceReads.today(api, token)
                check(todayResp.success) { "Attendance read was not confirmed" }
                val dayResp = sessionsRead.await()
                currentCoroutineContext().ensureActive()
                if (!canPublish()) return@launch

                val attendance = todayResp.attendance
                val totalMinutes = attendance?.totalMinutes ?: 0

                val firstPunchIn = dayResp?.firstPunchIn ?: attendance?.firstPunchIn
                val lastPunchOut = dayResp?.lastPunchOut ?: attendance?.lastPunchOut
                val hasOpenSession = attendance?.hasOpenSession == true ||
                    dayResp?.hasOpenSession == true
                // `isClockedIn` drives the live "today" ticker and the clocked-in
                // header. It must reflect ONLY the app's own punches — a
                // biometric (gate) punch-out must never flip the app to "clocked
                // out", nor a biometric punch-in flip it back. So derive it from
                // the mobile sessions, NOT the server's hasOpenSession (which
                // counts every punch source).
                val sessions = (dayResp?.sessions ?: attendance?.sessions).orEmpty()
                val clockedOutOnMobileForUi = AttendanceTrackingGate.wasClockedOutOnMobile(sessions)
                val hasClockedInTodayForUi =
                    AttendanceTrackingGate.isClockedInForToday(firstPunchIn, hasOpenSession)
                // "Clocked in" (drives the live ticker, header and range label)
                // now means ON THE CLOCK: punched in today and the latest event
                // isn't a mobile clock-out. So a biometric gate punch-in counts,
                // and a gate punch-out never flips it off — only a mobile
                // clock-out does. (Was mobile-punches-only via
                // computeMobileClockedIn; the user now wants gate punches to
                // drive the clocked-in state.)
                val isClockedInForUi = hasClockedInTodayForUi && !clockedOutOnMobileForUi
                val range = buildRangeLabel(firstPunchIn, lastPunchOut, isClockedInForUi)

                val aggregateMinutes = dayResp?.cumulativeMinutes ?: totalMinutes

                val fresh = AttendanceFlowState(
                    isLoading = false,
                    isSubmitting = submission.isActive,
                    hasLoaded = true,
                    isClockedIn = isClockedInForUi,
                    hasClockedInToday = hasClockedInTodayForUi,
                    clockedOutOnMobile = clockedOutOnMobileForUi,
                    todayMinutes = totalMinutes,
                    todayHours = formatMinutesForToday(totalMinutes),
                    latestTotalHours = formatMinutesForPeriod(aggregateMinutes),
                    latestRange = range,
                    firstPunchInIso = firstPunchIn,
                    lastPunchOutIso = lastPunchOut,
                    closedTodayMinutes = totalMinutes,
                    // Optional monthly data must never hold today's clock.
                    payPeriodLabel = _uiState.value.payPeriodLabel,
                    payPeriodMinutes = _uiState.value.payPeriodMinutes,
                    payPeriodHours = _uiState.value.payPeriodHours,
                    startedAtGate =
                        com.manjugroups.m_connect.attendance.MobileDayStart.startedElsewhere(sessions),
                    hasOpenPunchNow = hasOpenSession,
                )
                // Persist the authoritative server snapshot so the next cold
                // start can paint it while offline. Cache the server truth (not
                // the pending overlay) — once the queue flushes the server row
                // becomes canonical and re-overlaying stays correct.
                appCtx?.let { writeCachedTodayState(it, fresh) }
                // A punch may still be sitting in the offline queue (not yet
                // synced) — the server won't know about it, so OR it into the
                // displayed state or today would wrongly read as not-clocked-in.
                val withPending = appCtx?.let { overlayPendingPunch(it, fresh, dayResp) } ?: fresh
                val withConfirmed = overlayConfirmedPunch(withPending)
                _uiState.value = mergeAttendanceRefresh(withConfirmed, _uiState.value, submission.isActive)
                if (withConfirmed != withPending && catchUpRefreshes < MAX_CATCH_UP_REFRESHES) {
                    // Server snapshot is behind the punch it already confirmed;
                    // look again shortly rather than waiting for the next poll.
                    catchUpRefreshes++
                    viewModelScope.launch {
                        kotlinx.coroutines.delay(CATCH_UP_REFRESH_MS)
                        loadTodayAttendance(token, context)
                    }
                }
                val (periodLabel, periodMinutes) = loadCurrentMonthSummary(token) ?: return@launch
                currentCoroutineContext().ensureActive()
                if (canPublish()) {
                    _uiState.update { it.copy(
                        payPeriodLabel = periodLabel,
                        payPeriodMinutes = periodMinutes,
                        payPeriodHours = formatMinutesForToday(periodMinutes),
                    ) }
                    appCtx?.let { writeCachedTodayState(it, fresh.copy(
                        payPeriodLabel = periodLabel,
                        payPeriodMinutes = periodMinutes,
                        payPeriodHours = formatMinutesForToday(periodMinutes),
                    )) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!canPublish()) return@launch
                // Offline / fetch failed: do NOT collapse to the empty default
                // (which reads as not-clocked-in → "absent"). Keep the cached
                // last-known status and overlay any queued offline punch.
                val base = _uiState.value.takeIf { it.hasLoaded }
                    ?: appCtx?.let { readCachedTodayState(it) } ?: _uiState.value
                val withPending = appCtx?.let { overlayPendingPunch(it, base) } ?: base
                _uiState.value = mergeAttendanceRefresh(
                    withPending.copy(isLoading = false), _uiState.value, submission.isActive,
                )
            }
        }
    }

    /** Cache key for today's attendance snapshot, namespaced by staff + date so
     *  a stale "clocked in" from yesterday can never leak into a fresh day. */
    private fun todayCacheKey(appCtx: Context): String? {
        val staffId = SessionManager(appCtx).staffId?.takeIf { it.isNotBlank() } ?: return null
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return "attn_today:$staffId:$today"
    }

    private fun readCachedTodayState(appCtx: Context): AttendanceFlowState? {
        val key = todayCacheKey(appCtx) ?: return null
        return LocalCache.get(appCtx, key, AttendanceFlowState::class.java)
            ?.copy(isLoading = false, isSubmitting = false)
    }

    private fun writeCachedTodayState(appCtx: Context, state: AttendanceFlowState) {
        val key = todayCacheKey(appCtx) ?: return
        LocalCache.put(
            appCtx,
            key,
            state.copy(isLoading = false, isSubmitting = false),
            System.currentTimeMillis(),
        )
    }

    /**
     * OR any queued-but-unsynced offline punch for TODAY into [base]. The server
     * hasn't seen a queued punch, so without this an offline clock-in would show
     * as not-clocked-in / absent until the sync worker flushes. Only strengthens
     * the timeline: if the latest queued event today is newer than anything the
     * server knows, it wins; otherwise the server state stands.
     */
    private suspend fun overlayPendingPunch(
        appCtx: Context,
        base: AttendanceFlowState,
        confirmedDay: com.manjugroups.m_connect.network.DaySessionsResponse? = null,
    ): AttendanceFlowState {
        val pending = try { withContext(Dispatchers.IO) {
            val dao = GeoTrackDatabase.getInstance(appCtx).pendingPunchDao()
            val staffId = SessionManager(appCtx).staffId
            val rows = dao.listAll().filter { it.staffId.isNullOrBlank() || it.staffId == staffId }
            val resolved = rows.filter { it.reviewReason != null && confirmedDay != null &&
                recordedPunchMatches(it, confirmedDay) }
            for (punch in resolved) {
                dao.deleteById(punch.id)
                punch.photoPath?.let { runCatching { File(it).delete() } }
            }
            if (resolved.isNotEmpty()) PunchSyncWorker.enqueue(appCtx)
            rows.filter { row -> resolved.none { it.id == row.id } }
        } } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return base
        }
        if (pending.isEmpty()) return base
        val todayPrefix = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).toString()
        val todays = pending
            .filter { pendingPunchDay(it) == todayPrefix }
            .takeWhile { it.reviewReason == null }
            .map { PendingPunchLite(it.isPunchIn, it.clientPunchTime) }
        return mergePendingPunch(base, todays).copy(
            pendingPunchReview = pending.firstOrNull { it.reviewReason != null }?.let {
                "Offline punch needs HR review. ${it.reviewReason} Your saved time and selfie are kept."
            },
        )
    }

    /**
     * Fetches the current calendar month's daily attendance and returns
     * (humanLabel, summedMinutes). Unknown must not become a confirmed zero.
     */
    private suspend fun loadCurrentMonthSummary(token: String): Pair<String, Int>? {
        val tz = TimeZone.getTimeZone("Asia/Kolkata")
        val cal = java.util.Calendar.getInstance(tz)
        cal.set(java.util.Calendar.DAY_OF_MONTH, 1)
        val ymd = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }
        val from = ymd.format(cal.time)
        val firstDate = cal.time
        cal.set(
            java.util.Calendar.DAY_OF_MONTH,
            cal.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)
        )
        val to = ymd.format(cal.time)
        val lastDate = cal.time

        val labelFmt = SimpleDateFormat("d MMM yyyy", Locale.getDefault()).apply {
            timeZone = tz
        }
        val label = "Paid Period ${labelFmt.format(firstDate)} - ${labelFmt.format(lastDate)}"

        val summed = try {
            val resp = monthReads.read(viewModelScope, Triple(token, from, to)) {
                api.getMyAttendance(token, fromDate = from, toDate = to)
            }
            if (resp.success) resp.records.sumOf { it.totalMinutes ?: 0 } else return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        return label to summed
    }

    fun punchIn(
        token: String,
        latitude: Double?,
        longitude: Double?,
        address: String?,
        selfieFile: File?,
        deviceId: String?,
        context: Context? = null,
        remarks: String? = null,
    ) {
        submitPunch(
            mode = PunchMode.PUNCH_IN,
            token = token,
            latitude = latitude,
            longitude = longitude,
            address = address,
            selfieFile = selfieFile,
            deviceId = deviceId,
            context = context,
            remarks = remarks,
        )
    }

    fun punchOut(
        token: String,
        latitude: Double?,
        longitude: Double?,
        address: String?,
        selfieFile: File?,
        deviceId: String?,
        context: Context? = null,
        remarks: String? = null,
    ) {
        submitPunch(
            mode = PunchMode.PUNCH_OUT,
            token = token,
            latitude = latitude,
            longitude = longitude,
            address = address,
            selfieFile = selfieFile,
            deviceId = deviceId,
            context = context,
            remarks = remarks,
        )
    }


    /**
     * Selfie upload started as soon as the confirm screen opens, so Confirm
     * only has to send the punch. The upload is three network calls (create,
     * PUT, complete) and used to begin only after Confirm was tapped.
     */
    private data class PreparedSelfie(
        val path: String,
        val token: String,
        val upload: kotlinx.coroutines.Deferred<StorageUploader.Result>,
    )

    private var preparedSelfie: PreparedSelfie? = null

    /** Starts the confirm screen's selfie upload in the background (idempotent per file). */
    fun prepareSelfie(token: String, selfieFile: File?) {
        if (selfieFile == null || !selfieFile.exists() || token.isBlank()) return
        val current = preparedSelfie
        if (current != null && current.path == selfieFile.absolutePath && current.token == token) return
        current?.upload?.cancel()
        preparedSelfie = PreparedSelfie(
            path = selfieFile.absolutePath,
            token = token,
            upload = viewModelScope.async {
                val timing = AttendanceTiming()
                var outcome = AttendanceTiming.Outcome.FAILED
                try {
                    val compressed = timing.stage(AttendanceTiming.Stage.PHOTO_PREPARATION) {
                        withContext(Dispatchers.IO) {
                            runCatching { compressSelfie(selfieFile) }.getOrDefault(selfieFile)
                        }
                    }
                    timing.stage(AttendanceTiming.Stage.PHOTO_UPLOAD) { uploadSelfie(token, compressed) }.also {
                        if (!it.storageId.isNullOrBlank()) outcome = AttendanceTiming.Outcome.SUCCESS
                    }
                } finally { timing.finish(AttendanceTiming.Flow.SELFIE, outcome, IssueReporter::attendanceTiming) }
            },
        )
    }

    /**
     * The prepared upload's result for this file, or null to upload now. A
     * failed result is used once (offline queues straight away instead of
     * waiting for a second timeout) and then dropped, so a retry re-uploads.
     */
    private suspend fun preparedUpload(token: String, selfieFile: File): StorageUploader.Result? {
        val prepared = preparedSelfie?.takeIf { it.path == selfieFile.absolutePath && it.token == token }
            ?: return null
        val result = try {
            prepared.upload.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: Exception) {
            null
        }
        if (result == null || result.storageId.isNullOrBlank()) {
            if (preparedSelfie === prepared) preparedSelfie = null
        }
        return result
    }

    private fun submitPunch(
        mode: PunchMode,
        token: String,
        latitude: Double?,
        longitude: Double?,
        address: String?,
        selfieFile: File?,
        deviceId: String?,
        context: Context?,
        remarks: String? = null,
    ) {
        if (selfieFile == null || !selfieFile.exists()) {
            viewModelScope.launch {
                _events.emit(AttendanceFlowEvent.Error(mode, "Selfie photo is required."))
            }
            return
        }
        if (!submission.tryBegin()) return
        // A missing GPS fix must NOT block the punch: offline / indoors the
        // device often can't resolve a location, and that's exactly when staff
        // still need to clock in. The punch records (and queues offline) with
        // whatever location we have — the backend accepts an optional location.

        // Capture the REAL tap time up front (before the selfie upload / API
        // call). Sent as clientPunchTime so attendance records when the staff
        // actually punched — not the later server-receive/sync time — and it's
        // the timestamp a queued offline punch replays with.
        val punchIso = OfflinePunchQueue.nowIso()

        // We used to emit Success optimistically before the API call to make
        // the UI feel instant. That's wrong for punch: when the server rejects
        // (e.g. HTTP 500 "No active punch-in found for today"), the user
        // still saw a "Clock out successful" sheet because the early Success
        // had already fired. Now we wait for the actual response and only
        // emit Success when the server confirms it.
        val previousState = _uiState.value
        _uiState.update {
            it.copy(
                isSubmitting = true,
                isClockedIn = mode == PunchMode.PUNCH_IN,
                // Once the user has punched in today, hasClockedInToday is
                // sticky — clock-outs do NOT reset it. A fresh PUNCH_IN of
                // course flips it on. This matches the one-time-Clock-In
                // rule used everywhere outside the live ticker.
                hasClockedInToday = it.hasClockedInToday || mode == PunchMode.PUNCH_IN,
                // A mobile clock-out becomes the latest event → disable the
                // button optimistically; a mobile clock-in clears it.
                clockedOutOnMobile = mode == PunchMode.PUNCH_OUT,
            )
        }

        viewModelScope.launch {
            val timing = AttendanceTiming()
            var timingOutcome = AttendanceTiming.Outcome.FAILED
            try {
                _events.emit(AttendanceFlowEvent.Loading(mode))
                // Usually already uploaded while the confirm screen was open;
                // otherwise (not prepared, failed, offline) upload it now.
                val upload = timing.stage(AttendanceTiming.Stage.UPLOAD_WAIT) {
                    preparedUpload(token, selfieFile) ?: run {
                        val compressed = timing.stage(AttendanceTiming.Stage.PHOTO_PREPARATION) {
                            withContext(Dispatchers.IO) {
                                runCatching { compressSelfie(selfieFile) }.getOrDefault(selfieFile)
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        timing.stage(AttendanceTiming.Stage.PHOTO_UPLOAD) { uploadSelfie(token, compressed) }
                    }
                }
                currentCoroutineContext().ensureActive()
                val storageId = upload.storageId
                if (storageId.isNullOrBlank()) {
                    // The selfie upload couldn't reach the server → we're offline.
                    // Queue the punch with the LOCAL selfie (uploaded on flush)
                    // so it's never lost. Only for a genuine network failure — a
                    // server rejection (e.g. photo too large) still fails loudly.
                    if (AttendanceFailure.uploadFailure(upload) == AttendanceFailure.Offline && context != null &&
                        queueOfflinePunch(mode, punchIso, latitude, longitude, selfieFile, address, context)
                    ) {
                        timingOutcome = AttendanceTiming.Outcome.OFFLINE
                        return@launch
                    }
                    rollbackOptimistic(previousState)
                    _events.emit(
                        AttendanceFlowEvent.SubmissionFailed(
                            mode,
                            "Failed to upload selfie." +
                                " ${AttendanceFailure.serverMessage(upload.errorMessage)}" +
                                " Please try again.",
                        ),
                    )
                    return@launch
                }

                val request = PunchRequest(
                    latitude = latitude,
                    longitude = longitude,
                    address = address,
                    photo = storageId,
                    deviceId = deviceId,
                    source = "mobile",
                    remarks = remarks?.takeIf { it.isNotBlank() },
                    clientPunchTime = punchIso,
                )

                val response = timing.stage(AttendanceTiming.Stage.PUNCH_API) {
                    if (mode == PunchMode.PUNCH_IN) api.punchIn(token, request)
                    else api.punchOut(token, request)
                }

                if (!response.success) {
                    rollbackOptimistic(previousState)
                    val message = AttendanceFailure.serverMessage(response.error)
                    if (!emitAlreadyRecorded(mode, message, token, context)) {
                        _events.emit(AttendanceFlowEvent.SubmissionFailed(mode, message))
                    }
                    return@launch
                }

                // Confirmed by the server: show it now. The GeoTrack start-up
                // below used to run BEFORE this, so the staff waited on its
                // network calls after the punch had already succeeded.
                timingOutcome = AttendanceTiming.Outcome.SUCCESS
                timing.stage(AttendanceTiming.Stage.CONFIRMATION) {
                    confirmedPunch = mode to System.currentTimeMillis()
                    catchUpRefreshes = 0
                    _uiState.update { it.copy(isSubmitting = false) }
                    _events.emit(
                        AttendanceFlowEvent.Success(
                            mode,
                            if (mode == PunchMode.PUNCH_IN) "Punched in successfully." else "Punched out successfully.",
                        ),
                    )
                }
                timing.stage(AttendanceTiming.Stage.TRACKING_REFRESH) {

                    // Outlives the screen (and this ViewModel): tracking must
                    // start or stop even when the staff leaves right away.
                    context?.let { ctx ->
                        val appCtx = ctx.applicationContext
                        kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob()).launch {
                        GeoTrackBootstrapSync.onPunchRecorded(
                            context = appCtx,
                            punchedIn = mode == PunchMode.PUNCH_IN,
                            contextId = response.attendanceId,
                            occurredAt = parseMillis(punchIso) ?: System.currentTimeMillis(),
                            lat = latitude,
                            lng = longitude,
                            api = geoApi,
                        )
                        if (mode == PunchMode.PUNCH_OUT) {
                            // Clocking out also ends any active On-Duty trip — a
                            // forgotten on-duty must not keep accumulating travel
                            // routes past the shift. Clear it locally (immediate UI)
                            // and close it server-side. The backend also closes it on
                            // ANY punch (incl. biometric) as the authoritative bound.
                            val sm = SessionManager(appCtx)
                            if (sm.isOnDuty) {
                                val tripId = sm.onDutyTripId
                                sm.clearOnDutyDetails()
                                com.manjugroups.m_connect.geotrack.service.TrackingNotification.refresh(appCtx)
                                runCatching {
                                    api.completeOnDutyTrip(
                                        token,
                                        com.manjugroups.m_connect.network.CompleteOnDutyTripRequest(
                                            tripId = tripId,
                                            lat = null,
                                            lng = null,
                                            address = null,
                                            proofPhotoIds = null,
                                            proofNote = null,
                                        ),
                                    )
                                }
                            }
                        }
                        }
                    }

                    loadTodayAttendance(token, context)
                }
            } catch (cancelled: CancellationException) {
                timingOutcome = AttendanceTiming.Outcome.CANCELLED
                rollbackOptimistic(previousState)
                throw cancelled
            } catch (e: Exception) {
                timingOutcome = AttendanceTiming.Outcome.FAILED
                val failure = try {
                    AttendanceFailure.route(e)
                } catch (cancelled: CancellationException) {
                    rollbackOptimistic(previousState)
                    throw cancelled
                }
                if (failure == AttendanceFailure.Offline && context != null &&
                    queueOfflinePunch(mode, punchIso, latitude, longitude, selfieFile, address, context)
                ) {
                    timingOutcome = AttendanceTiming.Outcome.OFFLINE
                    return@launch
                }
                // Server rejection, or the offline queue itself failed — restore
                // the prior state and surface the error.
                rollbackOptimistic(previousState)
                val message = (failure as? AttendanceFailure.Rejected)?.message
                    ?: AttendanceFailure.UNCONFIRMED
                if (!emitAlreadyRecorded(mode, message, token, context)) {
                    _events.emit(AttendanceFlowEvent.SubmissionFailed(mode, message))
                }
            } finally {
                timing.finish(if (mode == PunchMode.PUNCH_IN) AttendanceTiming.Flow.PUNCH_IN else AttendanceTiming.Flow.PUNCH_OUT, timingOutcome, IssueReporter::attendanceTiming)
                submission.finish()
                _uiState.update { it.copy(isSubmitting = false) }
            }
        }
    }

    /**
     * The server refused the punch because it is already in place (clocked in
     * or out elsewhere while this screen was open, or a stale button). Reload
     * today's attendance so every screen shows the real state, and report it
     * as information, not a failure. Returns false for any other rejection.
     */
    private suspend fun emitAlreadyRecorded(
        mode: PunchMode,
        message: String,
        token: String,
        context: Context?,
    ): Boolean {
        val already = AttendanceFailure.alreadyRecorded(message) ?: return false
        _events.emit(AttendanceFlowEvent.AlreadyRecorded(mode, already.message, already.clockedIn))
        loadTodayAttendance(token, context)
        return true
    }

    /**
     * Queue a punch that couldn't reach the server (offline) with its real tap
     * time + local selfie, kick the sync worker, and report an offline-success.
     * Keeps the optimistic clocked-in/out state — the punch WILL land on sync.
     * Returns true when queued. Shared by both failure points (selfie-upload
     * failure and punch-call failure) so they behave identically.
     */
    private suspend fun queueOfflinePunch(
        mode: PunchMode,
        punchIso: String,
        latitude: Double?,
        longitude: Double?,
        selfieFile: File?,
        address: String?,
        context: Context,
    ): Boolean {
        val queued = OfflinePunchQueue.enqueue(
            context = context,
            isPunchIn = mode == PunchMode.PUNCH_IN,
            punchIso = punchIso,
            latitude = latitude,
            longitude = longitude,
            photoFile = selfieFile,
            address = address,
        )
        if (!queued) return false
        PunchSyncWorker.enqueue(context)
        if (mode == PunchMode.PUNCH_OUT) {
            stopTrackingForSavedClockOut(context, punchIso, latitude, longitude)
        }
        _uiState.update { it.copy(isSubmitting = false) }
        _events.emit(
            AttendanceFlowEvent.Success(
                mode,
                if (mode == PunchMode.PUNCH_IN)
                    "Punched in offline — will sync when online"
                else
                    "Punched out offline — will sync when online",
            ),
        )
        return true
    }

    /**
     * A clock-out saved on the phone ends tracking now, not when it syncs.
     * With no network until the next day, tracking used to run on from the
     * clock-out to the midnight cut-off. The stop works offline: tracking
     * stops here and the server-side end is queued with the tap time.
     */
    private fun stopTrackingForSavedClockOut(
        context: Context,
        punchIso: String,
        latitude: Double?,
        longitude: Double?,
    ) {
        val appCtx = context.applicationContext
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob()).launch {
            runCatching {
                GeoTrackBootstrapSync.onPunchRecorded(
                    context = appCtx,
                    punchedIn = false,
                    occurredAt = parseMillis(punchIso) ?: System.currentTimeMillis(),
                    lat = latitude,
                    lng = longitude,
                    api = geoApi,
                )
            }
        }
    }

    /**
     * Keeps a punch the server already confirmed on screen while the
     * server's attendance read catches up (see [confirmedPunch]).
     */
    private fun overlayConfirmedPunch(state: AttendanceFlowState): AttendanceFlowState {
        val (mode, at) = confirmedPunch ?: return state
        if (System.currentTimeMillis() - at > CONFIRMED_PUNCH_GRACE_MS) {
            confirmedPunch = null
            return state
        }
        return when (mode) {
            PunchMode.PUNCH_IN ->
                if (state.hasClockedInToday && !state.clockedOutOnMobile) {
                    confirmedPunch = null // server caught up
                    state
                } else {
                    state.copy(
                        isClockedIn = true,
                        hasClockedInToday = true,
                        clockedOutOnMobile = false,
                        firstPunchInIso = state.firstPunchInIso ?: SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date(at)),
                    )
                }
            PunchMode.PUNCH_OUT ->
                if (state.clockedOutOnMobile) {
                    confirmedPunch = null
                    state
                } else {
                    state.copy(isClockedIn = false, clockedOutOnMobile = true)
                }
        }
    }

    private fun rollbackOptimistic(previous: AttendanceFlowState) {
        _uiState.update {
            it.copy(
                isSubmitting = false,
                isClockedIn = previous.isClockedIn,
                hasClockedInToday = previous.hasClockedInToday,
                clockedOutOnMobile = previous.clockedOutOnMobile,
            )
        }
    }

    /**
     * Re-encodes the selfie to a max 1080px JPEG at quality 80 with EXIF rotation baked in.
     * Typical 3-5MB camera output drops to ~150-300KB → 10x faster upload on slow networks.
     * Falls back to the original file if anything goes wrong.
     */
    private fun compressSelfie(source: File): File {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return source

        val maxEdge = 1080
        var sample = 1
        var w = bounds.outWidth
        var h = bounds.outHeight
        while (w / sample > maxEdge * 2 || h / sample > maxEdge * 2) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1) }
        val decoded = BitmapFactory.decodeFile(source.absolutePath, decodeOpts) ?: return source

        val rotated = applyExifRotation(source, decoded)

        val scale = minOf(
            1f,
            maxEdge.toFloat() / rotated.width.toFloat(),
            maxEdge.toFloat() / rotated.height.toFloat(),
        )
        val finalBitmap = if (scale < 1f) {
            val scaledW = (rotated.width * scale).toInt().coerceAtLeast(1)
            val scaledH = (rotated.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(rotated, scaledW, scaledH, true).also {
                if (it !== rotated) rotated.recycle()
            }
        } else rotated

        val out = ByteArrayOutputStream()
        finalBitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        finalBitmap.recycle()

        val target = File(source.parentFile, "punch_compressed_${System.currentTimeMillis()}.jpg")
        FileOutputStream(target).use { it.write(out.toByteArray()) }
        return target
    }

    private fun applyExifRotation(source: File, bitmap: Bitmap): Bitmap {
        val degrees = try {
            val exif = ExifInterface(source.absolutePath)
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (_: Exception) {
            0f
        }
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    /** Minimal projection of a queued offline punch used by the pure overlay
     *  logic below — just the two fields that decide today's status. */
    internal data class PendingPunchLite(val isPunchIn: Boolean, val clientPunchTime: String)

    companion object {
        internal fun mergeAttendanceRefresh(
            fresh: AttendanceFlowState,
            current: AttendanceFlowState,
            isSubmitting: Boolean,
        ): AttendanceFlowState = if (isSubmitting) {
            fresh.copy(
                isSubmitting = true,
                isClockedIn = current.isClockedIn,
                hasClockedInToday = current.hasClockedInToday,
                clockedOutOnMobile = current.clockedOutOnMobile,
            )
        } else {
            fresh.copy(isSubmitting = false)
        }

        /** See [confirmedPunch]. */
        private const val CONFIRMED_PUNCH_GRACE_MS = 2 * 60_000L
        private const val CATCH_UP_REFRESH_MS = 4_000L
        private const val MAX_CATCH_UP_REFRESHES = 5

        /**
         * OR today's queued-but-unsynced punches into [base]. Pure so it can be
         * unit-tested without Room/Context. The server hasn't seen a queued
         * punch, so without this an offline clock-in would still read as
         * not-clocked-in / absent. Only STRENGTHENS the timeline: the queued
         * event wins only when it is newer than anything the server already
         * knows ([base]'s first-in / last-out); otherwise the server state
         * stands. Any queued punch-in makes the day count as clocked-in.
         */
        internal fun mergePendingPunch(
            base: AttendanceFlowState,
            todays: List<PendingPunchLite>,
        ): AttendanceFlowState {
            if (todays.isEmpty()) return base
            val firstPendingIn = todays.filter { it.isPunchIn }
                .minByOrNull { it.clientPunchTime }
                ?.clientPunchTime
            val latest = todays.maxByOrNull { parseMillis(it.clientPunchTime) ?: 0L }
                ?: return base
            val latestMs = parseMillis(latest.clientPunchTime) ?: 0L
            val baseLastMs = maxOf(
                base.firstPunchInIso?.let { parseMillis(it) } ?: 0L,
                base.lastPunchOutIso?.let { parseMillis(it) } ?: 0L,
            )
            val queuedIsNewer = latestMs >= baseLastMs
            return base.copy(
                hasLoaded = true,
                startedAtGate = false,
                hasClockedInToday = base.hasClockedInToday || todays.any { it.isPunchIn },
                isClockedIn = if (queuedIsNewer) latest.isPunchIn else base.isClockedIn,
                clockedOutOnMobile = if (queuedIsNewer) !latest.isPunchIn else base.clockedOutOnMobile,
                firstPunchInIso = base.firstPunchInIso?.takeIf { it.isNotBlank() } ?: firstPendingIn,
                // A queued (offline) clock-out is today's latest punch-out, so
                // the Today card can show its time before the server has it.
                lastPunchOutIso = if (queuedIsNewer && !latest.isPunchIn) {
                    latest.clientPunchTime
                } else {
                    base.lastPunchOutIso
                },
            )
        }

        /**
         * Which punch-out to show on the Attendance tab's Today card (MMS-286).
         *
         * "--" (null) while the user is on the clock or hasn't punched in today.
         * Once clocked out, the live state's latest punch-out wins, then the
         * day record's real punch-out. Before the live state has loaded, the
         * record decides on its own and an open session still reads "--".
         */
        internal fun todayPunchOutIso(
            hasPunchIn: Boolean,
            liveLoaded: Boolean,
            isClockedIn: Boolean,
            liveOutIso: String?,
            recordOutIso: String?,
            recordHasOpenSession: Boolean,
        ): String? {
            if (!hasPunchIn) return null
            val recordOut = recordOutIso?.takeIf { it.isNotBlank() }
            if (liveLoaded) {
                if (isClockedIn) return null
                return liveOutIso?.takeIf { it.isNotBlank() } ?: recordOut
            }
            return if (recordHasOpenSession) null else recordOut
        }

        internal fun formatMinutesForToday(totalMinutes: Int): String {
            val hours = totalMinutes / 60
            val minutes = totalMinutes % 60
            return String.format(Locale.US, "%02d:%02d Hrs", hours, minutes)
        }

        internal fun formatMinutesForPeriod(totalMinutes: Int): String {
            val hours = totalMinutes / 60
            val minutes = totalMinutes % 60
            return String.format(Locale.US, "%02d:%02d:00 hrs", hours, minutes)
        }

        internal fun buildRangeLabel(
            firstPunchIn: String?,
            lastPunchOut: String?,
            hasOpenSession: Boolean,
        ): String {
            val inLabel = firstPunchIn?.let { formatIsoToTime(it) } ?: "--"
            val outLabel = when {
                lastPunchOut != null -> formatIsoToTime(lastPunchOut)
                hasOpenSession -> "--"
                else -> "--"
            }
            return "$inLabel - $outLabel"
        }

        internal fun shouldTreatAsClockedIn(
            firstPunchIn: String?,
            hasOpenSession: Boolean,
        ): Boolean {
            return AttendanceTrackingGate.isClockedInForToday(firstPunchIn, hasOpenSession)
        }

        /**
         * Whether the user is currently clocked IN *by the mobile app*.
         *
         * Only the app's own punches count. We take the latest mobile punch-in
         * and the latest mobile punch-out; the user is clocked in iff there is a
         * mobile punch-in with no later mobile punch-out. Biometric (gate)
         * punches are ignored entirely, so a punch-out at the gate can never flip
         * the app to "clocked out", nor a gate punch-in flip it back on.
         *
         * Falls back to [fallback] only when the day has no mobile punch at all
         * (a purely-biometric day, or sessions not yet loaded), preserving the
         * previous behaviour for users who never clock in from the app.
         */
        internal fun computeMobileClockedIn(
            sessions: List<SessionData>,
            fallback: Boolean,
        ): Boolean {
            var lastMobileInMs: Long? = null
            var lastMobileOutMs: Long? = null
            for (s in sessions) {
                if (s.source.equals("mobile", ignoreCase = true) &&
                    !s.punchInTime.isNullOrBlank()
                ) {
                    val ms = parseMillis(s.punchInTime)
                    if (ms != null && (lastMobileInMs == null || ms > lastMobileInMs!!)) {
                        lastMobileInMs = ms
                    }
                }
                // Punch-out source falls back to the session source when absent.
                val outSource = s.punchOutSource ?: s.source
                if (outSource.equals("mobile", ignoreCase = true) &&
                    !s.punchOutTime.isNullOrBlank()
                ) {
                    val ms = parseMillis(s.punchOutTime)
                    if (ms != null && (lastMobileOutMs == null || ms > lastMobileOutMs!!)) {
                        lastMobileOutMs = ms
                    }
                }
            }
            val inMs = lastMobileInMs ?: return fallback
            return lastMobileOutMs == null || inMs > lastMobileOutMs!!
        }

        /**
         * True iff the person's most-recent attendance event today is a
         * *mobile* clock-out — the only state in which the mobile button is the
         * disabled "Clocked Out". Any later event (a punch-in of any source, or
         * a biometric gate punch-out) is "activity" that becomes the latest
         * event → the button returns to an enabled "Clock Out". So a biometric
         * gate punch (in OR out) after a mobile clock-out re-enables Clock Out,
         * while a biometric punch-out mid-shift never clocks the person out.
         */
        internal fun computeClockedOutOnMobile(sessions: List<SessionData>): Boolean {
            return AttendanceTrackingGate.wasClockedOutOnMobile(sessions)
        }

        internal fun formatIsoToTime(iso: String): String {
            val millis = parseMillis(iso) ?: return "--"
            val formatter = SimpleDateFormat("hh:mm a", Locale.getDefault())
            return formatter.format(Date(millis))
        }

        private fun parseMillis(iso: String): Long? {
            for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX")) {
                try {
                    val fmt = SimpleDateFormat(pattern, Locale.US)
                    return fmt.parse(iso)?.time
                } catch (_: Exception) {
                    // try next format
                }
            }
            return try {
                val fallback = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
                fallback.timeZone = TimeZone.getTimeZone("UTC")
                fallback.parse(iso.substringBefore("Z"))?.time
            } catch (_: Exception) {
                null
            }
        }
    }
}
