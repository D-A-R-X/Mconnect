package com.manjugroups.m_connect.geotrack

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.geotrack.service.GeoTrackService
import com.manjugroups.m_connect.network.DirectTrackingStartRequest
import com.manjugroups.m_connect.network.DirectTrackingStopRequest
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.notifications.PushTokenManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object GeoTrackBootstrapSync {

    // Outlives any screen, so a sync started as a screen closes still finishes.
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Runs [sync] without making the caller wait for it. For a screen that has
     * already saved its work and should not hold the user while tracking state
     * is refreshed. A failure is logged and ignored, as the awaited call does.
     */
    fun syncInBackground(context: Context, api: GeoTrackApi = GeoTrackApi.create()) {
        val appContext = context.applicationContext
        backgroundScope.launch {
            runCatching { sync(appContext, api = api) }.onFailure {
                android.util.Log.w("GeoTrackBootstrapSync", "Background sync failed", it)
            }
        }
    }
    suspend fun sync(
        context: Context,
        allowPromptConsent: Boolean = false,
        api: GeoTrackApi = GeoTrackApi.create(),
        attendanceOpenOverride: Boolean? = null,
        contextId: String? = null,
        startedAt: Long = System.currentTimeMillis(),
        lat: Double? = null,
        lng: Double? = null,
    ): Boolean {
        val appContext = context.applicationContext
        val session = SessionManager(appContext)
        if (!session.isLoggedIn) return false
        if (!session.geoTrackingEnabled) {
            // The stored flag may be stale (it used to change only at login).
            // Re-check before concluding this staff member must not be tracked.
            runCatching { GeoTrackingFlagRefresher.refresh(appContext) }
        }
        if (!session.geoTrackingEnabled) {
            endDirectSession(appContext, session, api, lat, lng, "tracking_not_enabled")
            return false
        }

        // Consent is asked when the app opens (the only caller that passes
        // allowPromptConsent = true is MainActivity's foreground sync) and
        // BEFORE the attendance check. It used to sit after it, so it could
        // only ever appear once the staff member had clocked in — landing on
        // top of the clock-in they had just made, every first login.
        GeoTrackConsentStore.reconcile(appContext, session)
        // A "Decline" is honoured for the moment, never for good. It used to
        // silence this prompt until the next login — for a tracked staffer
        // that is weeks with tracking off while they clock in every day (the
        // server shows exactly that cohort: punched in on the app, not one
        // call to the tracking service since). They are asked again on the
        // next app open; a short in-memory grace after the decline keeps the
        // screen from re-opening the instant they leave it.
        if (!session.geoConsentGiven &&
            allowPromptConsent && !GeoTrackConsentActivity.isActive &&
            !GeoTrackConsentActivity.declineGraceActive()
        ) {
            context.startActivity(Intent(context, GeoTrackConsentActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }

        val attendanceOpen = attendanceOpenOverride
            ?: AttendanceTrackingGate.hasOpenSessionNow(session.bearerToken)
        if (attendanceOpen == false) {
            endDirectSession(appContext, session, api, lat, lng, "attendance_session_closed")
            return false
        }
        if (attendanceOpen == null) {
            // Preserve a locally known active session during a temporary
            // attendance outage, but never create a new one without proof of
            // punch-in.
            applyDirectSession(appContext, session.activeTrackingSessionId)
            return session.shouldTrackNow
        }

        // Permission health is reconciled BEFORE the consent check, not after.
        // A reinstall wipes consent along with every runtime grant, so the
        // device that can do least is exactly the one that used to fall out of
        // this function before anything warned the person carrying it.
        queuePermissionHealth(appContext)

        if (!session.geoConsentGiven) {
            session.shouldTrackNow = false
            GeoTrackService.stop(appContext)
            return false
        }
        runCatching { GeoTrackEventQueue.flush(appContext, api, session) }

        val currentResponse = runCatching {
            api.getCurrentTrackingSession(session.bearerToken, staffId = session.staffId?.takeIf { it.isNotBlank() })
        }.getOrElse {
            // A timeout is not proof that no session exists. Keep the last
            // acknowledged local session and retry recovery later instead of
            // creating a duplicate tracking session.
            applyDirectSession(appContext, session.activeTrackingSessionId)
            return session.shouldTrackNow
        }
        if (!currentResponse.success) {
            applyDirectSession(appContext, session.activeTrackingSessionId)
            return session.shouldTrackNow
        }
        val current = currentResponse.data
        val active = current?.takeIf { it.state.equals("active", ignoreCase = true) }
        suspend fun startDirect(requestId: String) = runCatching {
            api.startDirectTracking(
                token = session.bearerToken,
                idempotencyKey = requestId,
                body = DirectTrackingStartRequest(
                    deviceId = session.trackingDeviceId,
                    contextId = contextId,
                    startedAt = startedAt,
                    lat = lat,
                    lng = lng,
                    batteryPct = batteryPct(appContext),
                ),
            ).takeIf { it.success }?.data
        }.getOrNull()
        val dayRequestId = startRequestId(session.trackingDeviceId, contextId, startedAt)
        val firstResolved = active ?: startDirect(dayRequestId)
        // The start request id is one per device per day, so once the day's
        // first session has ended (clocked out, then in again) the service
        // hands that ENDED session back. Tracking into it keeps the route
        // drawing but shows the staffer Offline for the rest of the day. A
        // punch-in just happened, so open a fresh session for it instead.
        val resolved = if (
            attendanceOpenOverride == true &&
            firstResolved?.state.equals("ended", ignoreCase = true)
        ) {
            startDirect("$dayRequestId-$startedAt") ?: firstResolved
        } else {
            firstResolved
        }

        if (resolved == null) {
            if (session.activeTrackingSessionId.isNullOrBlank()) {
                queueStart(appContext, session, contextId, startedAt, lat, lng)
            }
            applyDirectSession(appContext, session.activeTrackingSessionId)
            return session.shouldTrackNow
        }

        applyDirectSession(appContext, resolved.sessionId)

        // Fresh sign-in that landed inside a clock-in window → USER_LOGIN.
        if (session.pendingLoginEvent) {
            session.pendingLoginEvent = false
            runCatching {
                GeoTrackEventQueue.enqueue(
                    appContext,
                    "USER_LOGIN",
                    GeoTrackDeviceMeta.capture(appContext),
                )
            }
        }

        runCatching { GeoTrackEventQueue.flush(appContext, api, session) }
        return session.shouldTrackNow
    }

    suspend fun onPunchRecorded(
        context: Context,
        punchedIn: Boolean,
        contextId: String? = null,
        occurredAt: Long = System.currentTimeMillis(),
        lat: Double? = null,
        lng: Double? = null,
        api: GeoTrackApi = GeoTrackApi.create(),
    ): Boolean {
        val appContext = context.applicationContext
        val session = SessionManager(appContext)
        runCatching { com.manjugroups.m_connect.calls.MmsLineKeeper.onPunchAsync(appContext, punchedIn) }
        return if (punchedIn) {
            sync(
                context = appContext,
                // Never open the consent screen from the punch itself; it
                // interrupted the clock-in. MainActivity asks at app open.
                allowPromptConsent = false,
                api = api,
                attendanceOpenOverride = true,
                contextId = contextId,
                startedAt = occurredAt,
                lat = lat,
                lng = lng,
            )
        } else {
            endDirectSession(appContext, session, api, lat, lng, "attendance_punch_out", occurredAt)
            false
        }
    }

    suspend fun endForLogout(
        context: Context,
        api: GeoTrackApi = GeoTrackApi.create(),
    ) {
        val appContext = context.applicationContext
        endDirectSession(
            context = appContext,
            session = SessionManager(appContext),
            api = api,
            lat = null,
            lng = null,
            reason = "user_logout",
        )
    }

    private fun applyDirectSession(context: Context, sessionId: String?) {
        val session = SessionManager(context.applicationContext)
        val shouldTrack = !sessionId.isNullOrBlank()
        session.activeTrackingSessionId = sessionId
        session.shouldTrackNow = shouldTrack

        if (shouldTrack && GeoTrackService.hasRequiredLocationPermissions(context)) {
            GeoTrackService.start(context)
        } else {
            GeoTrackService.stop(context)
        }
    }

    private suspend fun endDirectSession(
        context: Context,
        session: SessionManager,
        api: GeoTrackApi,
        lat: Double?,
        lng: Double?,
        reason: String,
        endedAt: Long = System.currentTimeMillis(),
    ) {
        // Serialized with every other end (see GeoTrackStopGuard): a second
        // caller resolves the session again after the first one ended it.
        GeoTrackStopGuard.serialized {
            endDirectSessionLocked(context, session, api, lat, lng, reason, endedAt)
        }
        stopLocally(context, session, clearSession = false)
    }

    private suspend fun endDirectSessionLocked(
        context: Context,
        session: SessionManager,
        api: GeoTrackApi,
        lat: Double?,
        lng: Double?,
        reason: String,
        endedAt: Long,
    ) {
        val activeId = session.activeTrackingSessionId ?: runCatching {
            api.getCurrentTrackingSession(session.bearerToken, staffId = session.staffId?.takeIf { it.isNotBlank() }).data?.sessionId
        }.getOrNull()
        if (!activeId.isNullOrBlank() && GeoTrackStopGuard.wasEnded(activeId)) {
            // Already ended by another path a moment ago.
            if (session.activeTrackingSessionId == activeId) session.activeTrackingSessionId = null
            return
        }
        if (!activeId.isNullOrBlank()) {
            val requestId = "tracking-end-$activeId"
            val stopped = runCatching {
                api.stopDirectTracking(
                    token = session.bearerToken,
                    idempotencyKey = requestId,
                    body = DirectTrackingStopRequest(
                        sessionId = activeId,
                        endedAt = endedAt,
                        lat = lat,
                        lng = lng,
                        reason = reason,
                    ),
                ).success
            }.getOrElse { error ->
                // Unknown session = already ended; queueing it would retry forever.
                error is retrofit2.HttpException && GeoTrackQueuePolicy.isStopAlreadyGone(error.code())
            }
            if (stopped) {
                GeoTrackStopGuard.markEnded(activeId)
                session.activeTrackingSessionId = null
            } else {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    queueEnd(context, session, activeId, endedAt, lat, lng, reason)
                }
            }
        }
    }

    private suspend fun queuePermissionHealth(context: Context) {
        // Tell the STAFF MEMBER, not just the server.
        //
        // The red permission alert was only reconciled when MainActivity came
        // to the foreground. Someone who clocks in and pockets the phone never
        // sees it, so a device that cannot produce a single fix looks, to the
        // person carrying it, exactly like one that is tracking normally —
        // which is how sessions end up open all day having uploaded nothing.
        // Same shared key set the gate and the service already use, so the
        // three never disagree about what is missing.
        runCatching {
            com.manjugroups.m_connect.notifications.PermissionAlertNotification.update(
                context,
                BackgroundPermissionsGateDialog.missingPermissionKeys(context),
            )
        }

        val notificationPermission = PushTokenManager.hasNotificationPermission(context)
        val fineLocationPermission = hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
        val backgroundLocationPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            hasPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val activityRecognitionPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            hasPermission(context, Manifest.permission.ACTIVITY_RECOGNITION)
        val batteryOptimizationIgnored = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isIgnoringBatteryOptimizations(context.packageName)
        val missing = mutableListOf<String>()
        if (!notificationPermission) missing.add("notification")
        if (!fineLocationPermission) missing.add("fine_location")
        if (!backgroundLocationPermission) missing.add("background_location")
        if (!activityRecognitionPermission) missing.add("activity_recognition")
        if (batteryOptimizationIgnored == false) missing.add("battery_optimization")
        if (missing.isEmpty()) {
            queuePermissionCleared(context)
            return
        }

        GeoTrackEventQueue.enqueueDistinct(
            context,
            "PERMISSION_MISSING",
            mapOf(
                "missingPermissions" to missing.joinToString(","),
                "notificationPermission" to notificationPermission,
                "fineLocationPermission" to fineLocationPermission,
                "backgroundLocationPermission" to backgroundLocationPermission,
                "activityRecognitionPermission" to activityRecognitionPermission,
                "batteryOptimizationIgnored" to batteryOptimizationIgnored,
                "manufacturer" to Build.MANUFACTURER,
                "model" to Build.MODEL,
            ),
            signature = "permission_missing_${missing.sorted().joinToString("_")}",
        )
    }

    /**
     * Tells the backend the permissions are healthy again, so an open
     * PERMISSION_MISSING alert stops following the staff member around.
     *
     * The backend only clears PERMISSION_MISSING (and GPS_DISABLED /
     * LOCATION_DISABLED) when a heartbeat arrives carrying
     * `locationEnabled = true`. Heartbeats are otherwise sent only by the
     * tracking service, which runs only between clock-in and clock-out - so a
     * staff member who granted the permission outside that window kept the
     * alert until their NEXT clock-in, and the live board showed a problem
     * that had already been fixed.
     *
     * Deliberately conservative, because this runs on every sync:
     *  - nothing is sent unless every permission is granted AND the device
     *    location switch is really on, so the flag is never a lie;
     *  - `sessionId` and `trackingActive` are omitted, so a tick sent while a
     *    shift is running cannot disturb that session - the queue fills the
     *    session in from the active one, and the server leaves an absent
     *    `trackingActive` alone;
     *  - deduplicated to at most one every 30 minutes.
     */
    private suspend fun queuePermissionCleared(context: Context) {
        if (!BackgroundPermissionsGateDialog.isDeviceLocationEnabled(context)) return
        // Only while a shift is being tracked. Sent outside it, this heartbeat
        // made the live board show staff with no attendance as active ("9m
        // ago"), including overnight. The alert it clears is cleared at the
        // next clock-in instead.
        if (!SessionManager(context).shouldTrackNow) return
        GeoTrackEventQueue.enqueueDistinct(
            context,
            GeoTrackEventQueue.HEARTBEAT_EVENT_TYPE,
            buildMap {
                put("locationEnabled", true)
                put("appVersion", com.manjugroups.m_connect.BuildConfig.VERSION_NAME)
                batteryPct(context)?.let { put("batteryPct", it) }
            },
            signature = "permission_cleared",
            minIntervalMs = 30 * 60 * 1000L,
        )
    }

    private suspend fun queueStart(
        context: Context,
        session: SessionManager,
        contextId: String?,
        startedAt: Long,
        lat: Double?,
        lng: Double?,
    ) {
        val requestId = startRequestId(session.trackingDeviceId, contextId, startedAt)
        GeoTrackEventQueue.enqueueDistinct(
            context,
            GeoTrackEventQueue.TRACKING_START_EVENT_TYPE,
            buildMap {
                put("deviceId", session.trackingDeviceId)
                put("requestId", requestId)
                put("startedAt", startedAt)
                contextId?.let { put("contextId", it) }
                lat?.let { put("lat", it) }
                lng?.let { put("lng", it) }
                batteryPct(context)?.let { put("batteryPct", it) }
            },
            signature = requestId,
            minIntervalMs = 24 * 60 * 60 * 1000L,
            occurredAt = startedAt,
        )
        GeoTrackFlushWorker.enqueue(context)
    }

    private suspend fun queueEnd(
        context: Context,
        session: SessionManager,
        sessionId: String,
        endedAt: Long,
        lat: Double?,
        lng: Double?,
        reason: String,
    ) {
        val requestId = "tracking-end-$sessionId"
        GeoTrackEventQueue.enqueueDistinct(
            context,
            GeoTrackEventQueue.TRACKING_STOP_EVENT_TYPE,
            buildMap {
                put("sessionId", sessionId)
                put("deviceId", session.trackingDeviceId)
                put("requestId", requestId)
                put("endedAt", endedAt)
                put("reason", reason)
                lat?.let { put("lat", it) }
                lng?.let { put("lng", it) }
            },
            signature = requestId,
            minIntervalMs = 24 * 60 * 60 * 1000L,
            occurredAt = endedAt,
        )
        GeoTrackFlushWorker.enqueue(context)
    }

    private fun stopLocally(context: Context, session: SessionManager, clearSession: Boolean) {
        session.shouldTrackNow = false
        if (clearSession) session.activeTrackingSessionId = null
        GeoTrackService.stop(context)
    }

    private fun startRequestId(deviceId: String, contextId: String?, startedAt: Long): String =
        "tracking-start-$deviceId-${contextId ?: AttendanceDayBoundary.dateKey(startedAt)}"

    private fun batteryPct(context: Context): Int? =
        (context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
}
