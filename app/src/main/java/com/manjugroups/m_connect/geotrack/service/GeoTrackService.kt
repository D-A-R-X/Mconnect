package com.manjugroups.m_connect.geotrack.service

import android.annotation.SuppressLint
import android.Manifest
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.*
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.*
import com.manjugroups.m_connect.MainActivity
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.BuildConfig
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.geotrack.AttendanceTrackingGate
import com.manjugroups.m_connect.geotrack.GeoTrackBootstrapSync
import com.manjugroups.m_connect.geotrack.GeoTrackEventQueue
import com.manjugroups.m_connect.geotrack.GeoTrackFlightMode
import com.manjugroups.m_connect.geotrack.AttendanceDayBoundary
import com.manjugroups.m_connect.geotrack.GeoTrackFlushWorker
import com.manjugroups.m_connect.geotrack.GeoTrackPointFlusher
import com.manjugroups.m_connect.geotrack.data.GeoTrackDatabase
import com.manjugroups.m_connect.geotrack.trackingContext
import com.manjugroups.m_connect.geotrack.data.LocationPointEntity
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.HeartbeatRequest
import com.manjugroups.m_connect.network.LocationPoint
import com.manjugroups.m_connect.network.PushBatchRequest
import com.manjugroups.m_connect.network.TamperReportRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.DetectedActivity
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GeoTrackService : Service() {

    companion object {
        private const val TAG = "GeoTrackSvc"
        private const val NOTIFICATION_ID = 9001
        private const val CHANNEL_ID = "geotrack_channel"
        /** How often the service re-checks clock-in state and its session id. */
        private const val TRACKING_VERIFY_INTERVAL_MS = 10L * 60 * 1000
        private const val SYNC_INTERVAL_MS = 30_000L
        private const val HEARTBEAT_INTERVAL_MS = 75_000L
        /** Re-read Settings.Global after an airplane broadcast (OEMs write it late). */
        private const val AIRPLANE_RECHECK_MS = 1_500L
        /** A tick this close to due is sent rather than waited out. */
        private const val HEARTBEAT_EARLY_SLACK_MS = 5_000L
        /** Keeps the CPU up between the alarm firing and the heartbeat send. */
        private const val HEARTBEAT_TICK_WAKELOCK_MS = 20_000L
        private const val HEARTBEAT_ALARM_REQUEST_CODE = 9102
        private const val ACTION_HEARTBEAT_TICK = "com.manjugroups.m_connect.geotrack.HEARTBEAT_TICK"
        /**
         * A connectivity drop shorter than this (Wi-Fi → mobile handover, a
         * lift, a tunnel) is not reported: the timeline showed "Network
         * Offline" for every one of them.
         */
        private const val NETWORK_OFFLINE_CONFIRM_MS = 60_000L
        private const val LOCATION_INTERVAL_MS = 10_000L
        // Idle-shift power saving: when clocked in but physically STILL with no
        // active trip/visit, relax GPS to balanced/long-interval so the chip
        // idles, and sync less often. Snaps back to fast/precise the moment a
        // field activity starts or motion resumes.
        private const val IDLE_LOCATION_INTERVAL_MS = 150_000L // 2.5 min
        private const val IDLE_SYNC_INTERVAL_MS = 90_000L
        private const val RECENT_MOTION_MS = 120_000L // keep precise 2 min after motion
        // Store fixes up to 100 m: normal for city streets and indoor-to-road
        // (was 50 m, which dropped most of them). The 15 m / 50 m spacing
        // filters below still absorb jitter; the server accepts up to 250 m.
        private const val MAX_STORE_ACCURACY_M = 100f
        // A batched fix older than this is stamped "now" instead (stale cache).
        private const val MAX_FIX_AGE_MS = 15 * 60 * 1000L
        // Server "still clocked in?" check: how often, and how long to wait.
        private const val CLOCK_GATE_INTERVAL_MS = 5 * 60 * 1000L
        private const val CLOCK_GATE_TIMEOUT_MS = 15_000L
        // A raw-fix move must exceed this (and both fixes' error) to count as motion.
        private const val MIN_MOTION_DISTANCE_M = 120.0
        // Short, self-timing wakelock taken ONLY around a network sync burst
        // (not for the whole shift) so an upload can finish even if the device
        // is dozing. The OS auto-releases after this timeout as a safety net.
        private const val SYNC_WAKELOCK_MS = 15_000L
        // The persistent foreground notification is mandatory for a location
        // service. Its content is built by TrackingNotification and adapts to
        // the staff's field activity (On Duty / CP / SV / Fleet); it never
        // shows internal capture/sync/battery counters.
        private const val MAX_POINT_AGE_MS = 7L * 24 * 60 * 60 * 1000 // 7 days
        // Unsent points hang around for 30 days so a multi-day offline
        // period (field staff with no signal) still flushes when the
        // device reconnects, instead of silently losing the journey to
        // the 7-day cleanup.
        private const val MAX_UNSENT_POINT_AGE_MS = 30L * 24 * 60 * 60 * 1000
        private const val MAX_SYNC_RETRIES = 5
        // Batch sizing: drain the queue in chunks of 200 but flush up
        // to 25 chunks per sync cycle (5000 points = ~14 hours at 10s
        // intervals). That's enough to recover almost any realistic
        // offline period in a single cycle when the network returns.
        private const val BATCH_SIZE = 200
        private const val MAX_BATCHES_PER_SYNC = 25

        @Volatile
        var isRunning = false
            private set

        fun start(context: Context) {
            if (isRunning) {
                Log.d(TAG, "Service already running, skipping start")
                return
            }
            if (!hasRequiredLocationPermissions(context)) {
                Log.w(TAG, "Skipping GeoTrack start: required location permissions are not granted")
                return
            }
            Log.i(TAG, ">>> Starting GeoTrack service")
            val intent = Intent(context, GeoTrackService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { e ->
                Log.e(TAG, "Unable to start GeoTrack service: ${e.javaClass.simpleName}: ${e.message}", e)
                // Android 12+ refuses startForegroundService() from the
                // background unless the app is exempt from battery
                // optimisation. The 15-minute watchdog runs in the background,
                // so on a non-exempt phone this throws EVERY time: the session
                // sync that ran just before it still succeeded, the server
                // marks the staff member tracking_active, and the phone then
                // captures nothing at all.
                //
                // Measured on production 2026-09-24: of 220 phones with
                // tracking_active, 152 had their live_status row refreshed
                // inside 15 minutes while last_seen was a median 3.2 hours
                // stale — awake, online, reaching the server, capturing
                // nothing. Swallowing this exception is what made that
                // invisible on the device.
                //
                // The alert names battery_optimization, which is the setting
                // that actually lifts the restriction. update() clears itself
                // once nothing is missing, so this cannot get stuck.
                runCatching {
                    com.manjugroups.m_connect.notifications.PermissionAlertNotification.update(
                        context,
                        com.manjugroups.m_connect.geotrack.BackgroundPermissionsGateDialog
                            .missingPermissionKeys(context),
                    )
                }
            }
        }

        fun stop(context: Context) {
            Log.i(TAG, ">>> Stopping GeoTrack service")
            // Shift ended → drop any lingering field-activity so the next
            // shift's notification starts neutral (no stale cross-day timer).
            SessionManager(context.applicationContext).clearFieldActivity()
            context.stopService(Intent(context, GeoTrackService::class.java))
            removeActivityTransitions(context.applicationContext)
        }

        /**
         * The activity-transition registration is held by Play services, not
         * by our process. onDestroy removes it, but when Android kills the
         * process mid-shift onDestroy never runs, and the registration kept
         * waking the app after clock-out. Rebuild the same PendingIntent
         * (request code 100, see registerActivityRecognition) and remove it.
         */
        @SuppressLint("MissingPermission")
        private fun removeActivityTransitions(context: Context) {
            runCatching {
                val pi = PendingIntent.getBroadcast(
                    context, 100,
                    Intent(context, ActivityRecognitionReceiver::class.java),
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_MUTABLE,
                ) ?: return
                ActivityRecognition.getClient(context).removeActivityTransitionUpdates(pi)
                pi.cancel()
            }
        }

        fun hasRequiredLocationPermissions(context: Context): Boolean {
            val hasFine = context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasCoarse = context.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasFgsLocation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                context.checkSelfPermission(android.Manifest.permission.FOREGROUND_SERVICE_LOCATION) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            return (hasFine || hasCoarse) && hasFgsLocation
        }
    }

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var session: SessionManager
    private lateinit var db: GeoTrackDatabase
    private lateinit var api: GeoTrackApi
    private var locationManagerListener: android.location.LocationListener? = null

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var syncJob: Job? = null
    private var heartbeatJob: Job? = null
    private var startupGateJob: Job? = null
    private var attendanceDayBoundaryJob: Job? = null
    // Last flight-mode / location-off state we reported a tamper for. Lets the
    // heartbeat loop catch a change whose system broadcast was missed (app
    // killed + restarted, or the toggle flipped while backgrounded) so a
    // persistent tamper is never silently lost as a plain "heartbeat missed".
    private var lastAirplaneReported: Boolean? = null
    private var lastLocationEnabledReported: Boolean? = null
    private var cleanupJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // Thread-safe state
    @Volatile private var lastActivity = "STILL"
    @Volatile private var lastActivityConfidence = 0
    private val pointsCaptured = AtomicInteger(0)
    private val pointsSynced = AtomicInteger(0)
    private val firstLocationReceived = AtomicBoolean(false)
    private val lastProcessedTime = AtomicLong(0L)
    // One fix at a time, in order (a batch, then the next batch).
    private val locationMutex = kotlinx.coroutines.sync.Mutex()
    // Live clock-in gate. GeoTrack must capture travel ONLY between punch-in
    // and punch-out, so we refuse to buffer points (and tear the service down)
    // the moment the attendance session is no longer open. It deliberately
    // starts false: no callback, heartbeat, network event, or tamper event is
    // allowed until the attendance APIs confirm an open punch session.
    @Volatile private var sessionOpen = false
    @Volatile private var clockGateStopped = false
    @Volatile private var trackingInitialized = false
    @Volatile private var verifiedAttendanceDay: String? = null
    private val offlineStartedAt = AtomicLong(0L)
    /** True once NETWORK_OFFLINE was actually queued for the current outage. */
    private val offlineReported = AtomicBoolean(false)

    /**
     * Networks that currently offer internet, from our own network callback.
     *
     * `ConnectivityManager.activeNetwork` is deliberately null while Android
     * BLOCKS this app's network (Doze, app standby, Data Saver) even though the
     * phone is online, and the per-network callback fires onLost for Wi-Fi
     * while mobile data is still up. Both made the app report "no network"
     * for a phone that had one, which the web timeline shows as "Network
     * Offline". The phone is offline only when this set is empty.
     */
    private val availableNetworks = java.util.concurrent.ConcurrentHashMap.newKeySet<android.net.Network>()

    /**
     * Wakes the heartbeat loop early: from the heartbeat alarm, or from a
     * location fix that arrives while a heartbeat is overdue.
     */
    private val heartbeatWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    @Volatile private var lastHeartbeatAt = 0L
    private var consecutiveSyncFailures = 0
    private var lastTrackingVerifyAt = 0L

    private var locationThread: HandlerThread? = null
    private var fusedLocationRegistered = false
    private var activityPendingIntent: PendingIntent? = null
    // Current fused GPS power mode. false = HIGH_ACCURACY (default/precise),
    // true = relaxed idle mode. Only ever true during an idle+still shift.
    @Volatile private var lowPowerLocationMode = false
    // Wall-clock of the last fix that showed real movement. Keeps precise mode
    // "sticky" for RECENT_MOTION_MS so we don't flap modes at stoplights.
    @Volatile private var lastMovingAtMs = 0L

    // Stationary dedup + GPS drift filter
    @Volatile private var lastStoredLat = 0.0
    @Volatile private var lastStoredLng = 0.0
    @Volatile private var lastStoredTimeMs = 0L
    private val STATIONARY_RADIUS_M = 50f       // Skip if within 50m of last stored point
    private val STATIONARY_PING_INTERVAL_MS = 5 * 60 * 1000L // 5 minutes
    // A position jump is a GPS GLITCH only if the device could not physically
    // have covered it in the elapsed time — judged by IMPLIED speed
    // (distance / time-since-last-fix), NOT the single fix's instantaneous
    // `speed`, which reads low/zero right after a signal gap (tunnel, dead-zone,
    // reacquisition) or in stop-and-go. The old speed-based teleport/drift
    // filters threw away legitimate multi-km highway jumps whenever that reading
    // was low, badly under-counting long trips (the "40 km → very less" bug).
    // 75 m/s = 270 km/h, above any road/rail travel, so genuine movement is
    // always kept; only a true glitch exceeds it. Applied only to jumps beyond
    // MIN_GLITCH_DISTANCE_M so ordinary short hops are never second-guessed.
    private val MAX_PLAUSIBLE_SPEED_MPS = 75.0
    private val MIN_GLITCH_DISTANCE_M = 100f

    // ── Receivers ──

    private val airplaneReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            // The broadcast carries the new state ("state" extra); some OEMs
            // write Settings.Global a moment later, so read the extra first and
            // re-check the setting (the source of truth) shortly after.
            val stamped = System.currentTimeMillis()
            val isOn = intent?.takeIf { it.hasExtra("state") }?.getBooleanExtra("state", false)
                ?: isAirplaneModeOn()
            Log.i(TAG, "Airplane mode changed: $isOn")
            serviceScope.launch {
                onAirplaneModeState(isOn, stamped)
                delay(AIRPLANE_RECHECK_MS)
                val settled = isAirplaneModeOn()
                if (settled != isOn) onAirplaneModeState(settled, System.currentTimeMillis())
            }
        }
    }

    private val airplaneStateLock = kotlinx.coroutines.sync.Mutex()

    /**
     * The one place flight mode is reported (broadcast, start-up and heartbeat
     * checks all come here), so each real change is reported exactly once,
     * stamped with when it happened. The phone is usually offline right after
     * turning flight mode on, so the event waits in the store-and-forward queue
     * with that time and is sent first when the network returns.
     */
    private suspend fun onAirplaneModeState(isOn: Boolean, occurredAt: Long, firstCheck: Boolean = false) {
        airplaneStateLock.withLock {
            if (!GeoTrackFlightMode.shouldReport(lastAirplaneReported, isOn, firstCheck)) {
                lastAirplaneReported = isOn
                return
            }
            lastAirplaneReported = isOn
            if (isOn) {
                // Flight mode explains the outage that follows: don't also
                // report a separate "network offline".
                offlineStartedAt.set(0L)
                offlineReported.set(false)
            }
            reportTamper(if (isOn) "AIRPLANE_MODE_ON" else "AIRPLANE_MODE_OFF", occurredAt)
        }
    }

    private val gpsReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val gpsEnabled = (getSystemService(LOCATION_SERVICE) as LocationManager)
                .isProviderEnabled(LocationManager.GPS_PROVIDER)
            Log.i(TAG, "GPS provider changed: enabled=$gpsEnabled")
            serviceScope.launch {
                reportTamper(if (gpsEnabled) "GPS_ENABLED" else "GPS_DISABLED")
            }
        }
    }

    private val shutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            Log.i(TAG, "Device shutdown broadcast: ${intent?.action}")
            // The process is about to die, so we can't rely on the coroutine
            // scope surviving — persist the event SYNCHRONOUSLY to Room (a fast
            // local insert). It replays to the server on the next boot/connect
            // via GeoTrackEventQueue, and DEVICE_SHUTDOWN is in the backend's
            // always-notify-on-replay set so the RO is still alerted.
            try {
                kotlinx.coroutines.runBlocking {
                    GeoTrackEventQueue.enqueue(
                        this@GeoTrackService,
                        "DEVICE_SHUTDOWN",
                        buildEventMetadataQuick(),
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Shutdown enqueue failed: ${e.message}")
            }
        }
    }

    // ── Location callback ──

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            // Every fix, oldest first. Android hands over several at once when
            // the screen is off / the phone dozes; keeping only the most
            // accurate one threw the rest of the path away (dashed gaps on
            // the map, a trip with a start and an end and nothing between).
            val fixes = result.locations.sortedBy { it.time }
            if (fixes.isEmpty()) return
            serviceScope.launch { locationMutex.withLock { fixes.forEach { processLocation(it) } } }
            // A fix wakes the CPU anyway: send an overdue heartbeat now rather
            // than whenever the sleeping loop's timer next gets CPU time.
            if (System.currentTimeMillis() - lastHeartbeatAt >= HEARTBEAT_INTERVAL_MS) {
                heartbeatWake.trySend(Unit)
            }
        }
    }

    // ── Lifecycle ──

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate")
        session = SessionManager(this)
        db = GeoTrackDatabase.getInstance(this)
        api = GeoTrackApi.create()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
        // Started walking / riding / driving → precise GPS now, not at the
        // next idle fix (the start of a trip after a long stop went missing).
        ActivityRecognitionReceiver.onTransition = { activity ->
            if (activity != "STILL" && activity != "UNKNOWN" && activity != "TILTING") {
                lastMovingAtMs = System.currentTimeMillis()
                lastActivity = activity
            }
            serviceScope.launch { runCatching { reevaluateLocationMode() } }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand — token=${session.token?.take(10)}...")
        if (!session.shouldTrackNow || session.activeTrackingSessionId.isNullOrBlank()) {
            Log.i(TAG, "No active tracking session from direct recovery; stopping service")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!hasRequiredLocationPermissions(this)) {
            Log.w(TAG, "Stopping GeoTrack service: required location permissions are not granted")
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (!startForegroundSafely()) {
            Log.w(TAG, "Stopping GeoTrack service: could not enter foreground state safely")
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_HEARTBEAT_TICK) onHeartbeatAlarm()

        if (trackingInitialized || startupGateJob?.isActive == true) {
            return START_STICKY
        }

        // Enter the foreground promptly (required by Android), but initialize
        // no tracking component until attendance is authoritatively open.
        startupGateJob = serviceScope.launch {
            val open = AttendanceTrackingGate.hasOpenSessionNow(session.bearerToken)
            val today = AttendanceDayBoundary.dateKey()
            if (!AttendanceTrackingGate.mayStartTrackingOffline(
                    open, session.shouldTrackNow, session.trackingVerifiedDay, today,
                )
            ) {
                Log.i(TAG, "GeoTrack cold start blocked: attendanceOpen=$open")
                if (open == false) {
                    session.shouldTrackNow = false
                    session.activeTrackingSessionId = null
                }
                clockGateStopped = true
                stopSelf()
                return@launch
            }
            if (open == true) session.trackingVerifiedDay = today
            else Log.i(TAG, "GeoTrack offline cold start: resuming today's confirmed shift")
            sessionOpen = true
            verifiedAttendanceDay = today
            scheduleAttendanceDayBoundaryStop()
            initializeTracking()
        }

        // A system restart repeats the same attendance gate before capture, so
        // active shifts retain Android's normal foreground-service resilience.
        return START_STICKY
    }

    private fun initializeTracking() {
        if (trackingInitialized || clockGateStopped) return
        trackingInitialized = true
        isRunning = true

        // No always-on wakelock: the location-type foreground service keeps
        // fused updates flowing in Doze. We only take a short timed wakelock
        // around each sync burst (see runWithSyncWakeLock).

        val hasFine = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasBackground = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        else true
        Log.i(TAG, "Permissions: FINE_LOCATION=$hasFine BACKGROUND_LOCATION=$hasBackground")
        if (!hasFine) Log.e(TAG, "FINE_LOCATION NOT GRANTED — GPS will NOT work!")
        serviceScope.launch { queuePermissionHealthEvents(hasFine, hasBackground) }
        if (!isGpsEnabled()) {
            serviceScope.launch { reportTamper("GPS_DISABLED") }
        }

        try { requestLocationUpdates() } catch (e: Exception) { Log.e(TAG, "Location registration failed: ${e.message}", e) }
        try { requestActivityRecognition() } catch (e: Exception) { Log.e(TAG, "Activity recognition failed: ${e.message}") }
        try { registerReceivers() } catch (e: Exception) { Log.e(TAG, "Receiver registration failed: ${e.message}") }

        // Flag a device that STARTED already in flight mode / with location off
        // as tampering right away, instead of waiting for a broadcast that
        // already fired or the first heartbeat tick.
        serviceScope.launch { emitTamperOnStateChange(isAirplaneModeOn(), isLocationEnabled()) }

        startSyncLoop()
        startHeartbeatLoop()
        startCleanupLoop()
        registerNetworkCallback()

        try { getLastLocationAndNotifyServer() } catch (e: Exception) { Log.e(TAG, "Server notify failed: ${e.message}") }

        Log.i(TAG, "Service fully initialized")
    }

    private fun startForegroundSafely(): Boolean {
        return runCatching {
            // Context-adaptive (On Duty / CP / SV / Fleet) — see TrackingNotification.
            val notification = TrackingNotification.build(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { e ->
            Log.e(TAG, "startForeground failed: ${e.message}", e)
        }.isSuccess
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        Log.i(TAG, "onDestroy — flushing ${pointsCaptured.get() - pointsSynced.get()} pending points")
        isRunning = false
        ActivityRecognitionReceiver.onTransition = null
        fusedClient.removeLocationUpdates(locationCallback)
        // Remove activity recognition
        activityPendingIntent?.let {
            try { ActivityRecognition.getClient(this).removeActivityTransitionUpdates(it) } catch (_: Exception) {}
        }
        // Remove LocationManager listener
        locationManagerListener?.let {
            try {
                (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(it)
            } catch (_: Exception) {}
        }
        locationThread?.quitSafely()
        locationThread = null
        unregisterReceivers()
        unregisterNetworkCallback()

        // Final flush is handed entirely to WorkManager — NEVER block here.
        // onDestroy runs on the MAIN thread; the previous runBlocking network
        // sync froze the UI thread into an ANR whenever the backend was slow.
        // That is the "app crashes after making a call" report: ending a call
        // tears down this service, onDestroy fired the blocking sync, the 40-
        // 60s backend latency stalled it well past the ANR window, and the
        // system killed the app. GeoTrackFlushWorker drains the SAME point +
        // event buffers off-thread, survives process death, is network-
        // constrained, and retries with backoff until the buffer is empty —
        // so nothing is lost by not syncing inline. Enqueue unconditionally;
        // it no-ops when the buffer is already empty.
        GeoTrackFlushWorker.enqueue(applicationContext)

        cancelHeartbeatAlarm()
        syncJob?.cancel()
        heartbeatJob?.cancel()
        startupGateJob?.cancel()
        attendanceDayBoundaryJob?.cancel()
        cleanupJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ── WakeLock ──
    //
    // We deliberately do NOT hold a wakelock for the whole tracking session.
    // A FOREGROUND_SERVICE_TYPE_LOCATION service keeps receiving fused
    // location updates even in Doze, so pinning the CPU awake for an entire
    // 8–10h shift was pure waste — it was the main reason devices overheated
    // and drained while sitting idle in a pocket. Instead we take a SHORT,
    // self-timing wakelock only around a network sync burst so the upload can
    // finish if the device happens to be dozing, then immediately let the CPU
    // sleep again.

    private suspend fun runWithSyncWakeLock(block: suspend () -> Unit) {
        val wl: PowerManager.WakeLock? = try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MConnect::GeoTrackSync")
                .apply { acquire(SYNC_WAKELOCK_MS) }
        } catch (e: Exception) {
            Log.e(TAG, "Sync wakelock acquire failed: ${e.message}")
            null
        }
        try {
            block()
        } finally {
            try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
        }
    }

    // ── Location ──

    @SuppressLint("MissingPermission")
    private fun requestLocationUpdates() {
        locationThread = HandlerThread("GeoTrackLocation").apply { start() }
        val looper = locationThread!!.looper

        // Primary: FusedLocationProviderClient (Google Play Services)
        try {
            // Start precise; reevaluateLocationMode() relaxes it later if the
            // shift goes idle + still.
            lowPowerLocationMode = false
            val req = buildFusedRequest(lowPower = false)

            fusedClient.requestLocationUpdates(req, locationCallback, looper)
                .addOnSuccessListener {
                    fusedLocationRegistered = true
                    Log.i(TAG, "FusedLocation registered")
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "FusedLocation FAILED: ${e.message} — falling back to LocationManager")
                    startLocationManagerFallback(looper)
                }
        } catch (e: Exception) {
            Log.e(TAG, "FusedLocation exception: ${e.message} — using LocationManager")
            startLocationManagerFallback(looper)
        }

        // Delayed fallback: if FusedLocation didn't register in 5 seconds, start LocationManager
        serviceScope.launch {
            delay(5_000)
            if (!fusedLocationRegistered) {
                Log.w(TAG, "FusedLocation not confirmed after 5s, starting LocationManager fallback")
                startLocationManagerFallback(looper)
            }
        }
    }

    /**
     * The fused location request for the current power mode.
     *  - precise (default): HIGH_ACCURACY @ 10s — full path fidelity.
     *  - low power (idle+still): BALANCED @ 2.5 min so the GPS chip idles;
     *    a cheap wifi/cell fix arrives every interval and, the instant it
     *    shows motion, we snap back to precise.
     *
     * No minimum distance in low power. It used to be 40 m, and a phone that
     * is still never moves 40 m, so Android delivered NO fix at all: the day
     * recorded zero points and the live map kept whatever position the row
     * last had (a (0,0) or (13,80) placeholder, or yesterday's spot), which
     * is the "shows me somewhere else" report. Storage is already limited for
     * a still phone (one point per 5 min within 50 m, see processLocation), so
     * dropping the filter adds a cheap fix every 2.5 min and no upload volume.
     */
    private fun buildFusedRequest(lowPower: Boolean): LocationRequest {
        return if (lowPower) {
            LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, IDLE_LOCATION_INTERVAL_MS)
                .setMinUpdateIntervalMillis(60_000)
                .setWaitForAccurateLocation(false)
                .build()
        } else {
            LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, LOCATION_INTERVAL_MS)
                .setMinUpdateIntervalMillis(5_000)
                .setWaitForAccurateLocation(false)
                .build()
        }
    }

    /**
     * Decide whether GPS should idle and re-register the fused request if the
     * mode changed. SAFE BY DESIGN: precise is forced whenever a field activity
     * (On Duty / CP / SV / Fleet) is running OR the staff is moving, so every
     * tracked trip keeps full fidelity. Low power engages only during an idle
     * shift while physically still — where accuracy doesn't matter and the old
     * always-HIGH_ACCURACY request was burning battery. Only touches the fused
     * stack; the LocationManager fallback is left alone.
     */
    @SuppressLint("MissingPermission")
    private fun reevaluateLocationMode() {
        if (!fusedLocationRegistered) return
        val hasFieldActivity = session.fieldActivity() != null
        val recognized = ActivityRecognitionReceiver.currentActivity
        val moving = (lastActivity != "STILL" && lastActivity != "UNKNOWN") ||
            (recognized != "STILL" && recognized != "UNKNOWN") ||
            (System.currentTimeMillis() - lastMovingAtMs < RECENT_MOTION_MS)
        val desiredLowPower = !hasFieldActivity && !moving
        if (desiredLowPower == lowPowerLocationMode) return
        val looper = locationThread?.looper ?: return
        try {
            fusedClient.requestLocationUpdates(buildFusedRequest(desiredLowPower), locationCallback, looper)
            lowPowerLocationMode = desiredLowPower
            Log.i(TAG, "Location mode → ${if (desiredLowPower) "LOW_POWER (idle+still)" else "HIGH_ACCURACY"}")
        } catch (e: Exception) {
            Log.w(TAG, "Re-register location failed: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationManagerFallback(looper: Looper) {
        if (locationManagerListener != null) return // Already registered
        try {
            // Only ever drive ONE location source at a time. If we're falling
            // back to LocationManager, stop fused first so the GPS chip isn't
            // pumped by both stacks at once (double the power draw / heat).
            try { fusedClient.removeLocationUpdates(locationCallback) } catch (_: Exception) {}
            fusedLocationRegistered = false
            val lm = getSystemService(LOCATION_SERVICE) as LocationManager

            val listener = object : android.location.LocationListener {
                override fun onLocationChanged(location: Location) {
                    serviceScope.launch { locationMutex.withLock { processLocation(location) } }
                }
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
                @Deprecated("Deprecated") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            }
            locationManagerListener = listener

            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, LOCATION_INTERVAL_MS, 0f, listener, looper)
                Log.i(TAG, "LocationManager GPS registered (fallback)")
            } else if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, LOCATION_INTERVAL_MS, 0f, listener, looper)
                Log.i(TAG, "LocationManager Network registered (fallback)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "LocationManager fallback failed: ${e.message}", e)
        }
    }

    // ── Activity Recognition ──

    @SuppressLint("MissingPermission")
    private fun requestActivityRecognition() {
        val transitions = listOf(
            DetectedActivity.STILL,
            DetectedActivity.WALKING,
            DetectedActivity.RUNNING,
            DetectedActivity.ON_BICYCLE,
            DetectedActivity.IN_VEHICLE
        ).flatMap { activity ->
            listOf(
                ActivityTransition.Builder()
                    .setActivityType(activity)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                    .build()
            )
        }

        val request = ActivityTransitionRequest(transitions)
        val intent = Intent(this, ActivityRecognitionReceiver::class.java)
        val pi = PendingIntent.getBroadcast(this, 100, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        activityPendingIntent = pi

        ActivityRecognition.getClient(this)
            .requestActivityTransitionUpdates(request, pi)
            .addOnSuccessListener { Log.i(TAG, "Activity recognition registered") }
            .addOnFailureListener { e -> Log.e(TAG, "Activity recognition failed: ${e.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun getLastLocationAndNotifyServer() {
        fusedClient.lastLocation
            .addOnSuccessListener { loc: Location? ->
                Log.i(TAG, "Last location: ${loc?.latitude},${loc?.longitude} (null=${loc == null})")
                serviceScope.launch {
                    // Send immediate heartbeat so battery shows up right away
                    val battery = getBatteryLevel()
                    val tickAt = System.currentTimeMillis()
                    val heartbeatRequestId = heartbeatRequestId(tickAt)
                    val startContext = session.trackingContext()
                    try {
                        api.heartbeat(
                            token = session.bearerToken,
                            idempotencyKey = heartbeatRequestId,
                            body = HeartbeatRequest(
                                sessionId = session.activeTrackingSessionId,
                                deviceId = session.trackingDeviceId,
                                requestId = heartbeatRequestId,
                                deviceSequence = tickAt,
                                batteryPct = battery,
                                appVersion = BuildConfig.VERSION_NAME,
                                recordedAt = tickAt,
                                lat = loc?.latitude,
                                lng = loc?.longitude,
                                networkAvailable = hasNetwork(),
                                permissionState = trackingPermissionState(),
                                movementMode = lastActivity,
                                trackingActive = true,
                                backgroundRestricted = isBackgroundRestricted(),
                                contextType = startContext.contextType,
                                contextId = startContext.contextId,
                            )
                        )
                        Log.i(TAG, "Initial heartbeat sent")
                    } catch (e: Exception) {
                        // Queue for replay like the periodic loop — the shift's
                        // very first battery/uptime tick must not vanish just
                        // because clock-in happened in a dead zone.
                        Log.w(TAG, "Initial heartbeat failed: ${e.message} — queueing for replay")
                        runCatching {
                            GeoTrackEventQueue.enqueue(
                                context = this@GeoTrackService,
                                eventType = GeoTrackEventQueue.HEARTBEAT_EVENT_TYPE,
                                metadata = buildMap {
                                    session.activeTrackingSessionId?.let { put("sessionId", it) }
                                    session.trackingDeviceId?.let { put("deviceId", it) }
                                    put("requestId", heartbeatRequestId)
                                    if (battery != null) put("batteryPct", battery)
                                    put("appVersion", BuildConfig.VERSION_NAME)
                                    loc?.latitude?.let { put("lat", it) }
                                    loc?.longitude?.let { put("lng", it) }
                                    put("networkAvailable", hasNetwork())
                                    put("permissionState", trackingPermissionState())
                                    put("movementMode", lastActivity)
                                    put("trackingActive", true)
                                    put("backgroundRestricted", isBackgroundRestricted())
                                    put("contextType", startContext.contextType)
                                    startContext.contextId?.let { put("contextId", it) }
                                },
                                occurredAt = tickAt,
                            )
                        }
                    }
                }
            }
            .addOnFailureListener { Log.e(TAG, "getLastLocation failed: ${it.message}") }
    }

    private suspend fun processLocation(location: Location) {
        // Clock-in gate — never buffer a point outside the punch-in → punch-out
        // window. `sessionOpen` flips false as soon as enforceClockInGate() sees
        // a closed session, so pre-clock-in and post-clock-out travel is dropped
        // before it ever reaches the local buffer or the server.
        if (!isInsideVerifiedAttendanceDay()) {
            stopForClosedAttendance("India attendance day ended")
            return
        }
        if (!sessionOpen || clockGateStopped) return
        // Timing uses WHEN THE FIX WAS TAKEN, not when we got to it: a batch
        // of fixes arrives together, and stamping them all "now" made every
        // point of the batch share one time (0 s segments on the timeline,
        // wrong speeds) and the 3 s dedup below discarded all but the first.
        val now = fixTimeOf(location, System.currentTimeMillis())
        // Dedup: skip a fix less than 3 s after the last processed one (atomic);
        // an older fix arriving late is dropped too, keeping the path in order.
        val last = lastProcessedTime.get()
        if (now - last < 3_000) return
        if (!lastProcessedTime.compareAndSet(last, now)) return // Another thread got here first

        // Prefer fine fixes (≤50m). But DON'T go silent when they never come:
        // indoors — and especially with "Precise location" toggled OFF
        // (approximate fixes ≈ 2km accuracy) — a device can fail this gate ALL
        // DAY. Previously every such fix was dropped outright, so the staff
        // stayed "Live" via heartbeat while the map pin never moved off the
        // punch-in point and the day recorded zero GPS. Fallback: when no
        // point has been stored for 5+ minutes, let ONE coarse fix (≤250m)
        // through, tagged with its real accuracy — the server accepts ≤250m
        // and the display-side pin stabilizer absorbs the wobble.
        // Motion check FIRST, before any fix is discarded. It used to run after
        // the accuracy gate and only on the fix's own speed: in low-power mode
        // the fixes are wifi/cell (often >50 m, speed 0), so it never fired and
        // the phone stayed on a fix every ~5 min all shift — a start pin and
        // then gaps. Motion = the fix's speed OR a real move between raw fixes
        // (beyond both fixes' error), or activity recognition saying so.
        noteMotion(location, now)

        if (location.accuracy > MAX_STORE_ACCURACY_M) {
            val sinceStoredMs = now - lastStoredTimeMs
            val coarseFallbackDue =
                location.accuracy <= 250f && sinceStoredMs >= 5 * 60_000L
            if (!coarseFallbackDue) {
                Log.d(TAG, "Skipping inaccurate point: accuracy=${location.accuracy}m")
                return
            }
            Log.d(
                TAG,
                "Storing coarse fallback point: accuracy=${location.accuracy}m " +
                    "(no stored fix for ${sinceStoredMs / 1000}s)",
            )
        }

        val isMock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) location.isMock
        else @Suppress("DEPRECATION") location.isFromMockProvider

        if (isMock) reportTamper("MOCK_LOCATION")


        // ── Smart dedup: different rules for moving vs stationary ──
        // An activity transition (still→vehicle, vehicle→still, …) forces the
        // next fix through the dedup so the mode change is visible on the
        // timeline even when the device hasn't moved far enough to store.
        val forceForTransition = ActivityRecognitionReceiver.consumeTransitionPending()
        if (lastStoredLat != 0.0 && !forceForTransition) {
            val distFromLast = distanceMeters(
                lastStoredLat, lastStoredLng,
                location.latitude, location.longitude
            )
            val timeSinceLastStore = now - lastStoredTimeMs
            // Implied speed over the gap decides glitch-vs-travel. Reject ONLY a
            // physically impossible jump (a true GPS glitch); keep every jump the
            // device could plausibly have made — including a multi-km one after a
            // signal gap, which the old instantaneous-speed filter wrongly dropped
            // and which caused long trips to under-count.
            val dtSeconds = (timeSinceLastStore / 1000.0).coerceAtLeast(0.001)
            val impliedSpeedMps = distFromLast / dtSeconds
            if (distFromLast > MIN_GLITCH_DISTANCE_M && impliedSpeedMps > MAX_PLAUSIBLE_SPEED_MPS) {
                Log.d(TAG, "Implausible jump: dist=${distFromLast}m in ${dtSeconds}s (implied ${impliedSpeedMps} m/s) — skipping")
                return
            }
            // Moving = the fix says so OR the implied speed does (covers a fast
            // jump whose single-fix speed under-reads after a gap).
            val isMoving = location.speed >= 1.5f || impliedSpeedMps >= 1.5

            if (isMoving) {
                // MOVING: store every point that's >15m apart (good density for road snapping)
                // Roads API needs points every ~50-100m for proper snapping
                // At 30 km/h city driving + 10s interval = ~83m spacing — perfect
                if (distFromLast < 15f) return
            } else {
                // Genuinely stationary: throttle to one ping / 5 min and suppress
                // sub-50m jitter — but a real move is never dropped (that's the
                // impossible-jump guard above, which honest travel passes).
                if (distFromLast < STATIONARY_RADIUS_M && timeSinceLastStore < STATIONARY_PING_INTERVAL_MS) {
                    return
                }
            }
        }

        // Infer activity from speed when activity recognition isn't available
        val activity = inferActivityFromSpeed(location.speed)
        val capturedContext = session.trackingContext()

        val entity = LocationPointEntity(
            lat = location.latitude,
            lng = location.longitude,
            accuracy = location.accuracy,
            speed = location.speed,
            bearing = location.bearing,
            altitude = if (location.hasAltitude()) location.altitude else null,
            activity = activity,
            activityConfidence = if (ActivityRecognitionReceiver.currentConfidence > 0) ActivityRecognitionReceiver.currentConfidence else 70,
            isMock = isMock,
            batteryPct = getBatteryLevel(),
            networkType = getNetworkType(),
            gpsEnabled = isGpsEnabled(),
            airplaneMode = isAirplaneModeOn(),
            recordedAt = now, // the fix's own time
            sessionId = session.activeTrackingSessionId,
            // Which trip this point belongs to, decided HERE rather than at
            // upload: a backlog flushed after the trip ended must keep the
            // trip it was recorded on.
            contextType = capturedContext.contextType,
            contextId = capturedContext.contextId,
        )

        db.locationPointDao().insert(entity)
        lastStoredLat = location.latitude
        lastStoredLng = location.longitude
        lastStoredTimeMs = now
        val captured = pointsCaptured.incrementAndGet()

        Log.d(TAG, "GPS #$captured: ${location.latitude},${location.longitude} spd=${location.speed} acc=${location.accuracy} act=$activity")

        // On first location, do an immediate sync
        if (firstLocationReceived.compareAndSet(false, true)) {
            Log.i(TAG, "First location received — triggering immediate sync")
            syncPoints()
        }
    }

    /**
     * The fix's own timestamp (UTC ms from GNSS / fused), or [wallNow] when it
     * is missing or implausible (a phone clock far off, a stale cached fix).
     */
    private fun fixTimeOf(location: Location, wallNow: Long): Long {
        val t = location.time
        return if (t > 0L && t <= wallNow + 30_000L && wallNow - t <= MAX_FIX_AGE_MS) t else wallNow
    }

    // Last raw fix seen (any accuracy), for motion detection only.
    private var lastRawLat = 0.0
    private var lastRawLng = 0.0
    private var lastRawAccuracy = 0f
    private var lastRawAtMs = 0L

    /** Marks motion and snaps GPS back to precise if it had been relaxed. */
    private fun noteMotion(location: Location, now: Long) {
        var moving = location.speed >= 1.5f
        if (!moving && lastRawAtMs > 0L && location.accuracy <= 250f) {
            val dist = distanceMeters(lastRawLat, lastRawLng, location.latitude, location.longitude)
            val dtSeconds = ((now - lastRawAtMs) / 1000.0).coerceAtLeast(1.0)
            // A real move: clearly beyond both fixes' error (so wifi/cell
            // wobble doesn't count) at walking speed or faster, and plausible.
            val errorBand = maxOf(MIN_MOTION_DISTANCE_M, (location.accuracy + lastRawAccuracy).toDouble())
            val impliedSpeed = dist / dtSeconds
            moving = dist > errorBand && impliedSpeed >= 1.5 && impliedSpeed <= MAX_PLAUSIBLE_SPEED_MPS
        }
        if (location.accuracy <= 250f) {
            lastRawLat = location.latitude
            lastRawLng = location.longitude
            lastRawAccuracy = location.accuracy
            lastRawAtMs = now
        }
        if (moving) {
            lastMovingAtMs = now
            if (lowPowerLocationMode) reevaluateLocationMode()
        }
    }

    private fun inferActivityFromSpeed(speedMps: Float): String {
        // Prefer activity recognition hardware data if available
        val recognized = ActivityRecognitionReceiver.currentActivity
        if (recognized != "STILL" && recognized != "UNKNOWN") {
            lastActivity = recognized
            lastActivityConfidence = ActivityRecognitionReceiver.currentConfidence
            return recognized
        }
        // Fallback: infer from GPS speed
        return when {
            speedMps < 0.5f -> "STILL"
            speedMps < 1.5f -> "ON_FOOT"
            speedMps < 3.0f -> "WALKING"
            speedMps < 8.0f -> "ON_BICYCLE"
            else -> "IN_VEHICLE"
        }
    }

    // ── Sync Loop ──

    /**
     * Listen for connectivity changes so we sync the moment network
     * returns instead of waiting up to 30 s for the next tick. Critical
     * for short outages (a tunnel, a building's dead zone) where the
     * staff doesn't want a visible gap on the Journey Timeline. Also
     * resets the failure backoff so a successful reconnect doesn't get
     * delayed by a previous string of failures.
     */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            val request = android.net.NetworkRequest.Builder()
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    availableNetworks.add(network)
                    Log.i(TAG, "Network available — kicking immediate sync")
                    consecutiveSyncFailures = 0
                    serviceScope.launch {
                        try { markNetworkOnlineIfNeeded() } catch (_: Exception) {}
                        // Events first: a flight-mode / location change queued
                        // offline reaches the web in seconds instead of waiting
                        // behind the location-point backlog.
                        try { syncEvents() } catch (_: Exception) {}
                        try { syncPoints() } catch (e: Exception) {
                            Log.w(TAG, "Immediate sync on reconnect failed: ${e.message}")
                        }
                        try { syncEvents() } catch (_: Exception) {}
                    }
                }
                override fun onLost(network: android.net.Network) {
                    availableNetworks.remove(network)
                    // One network going (Wi-Fi dropping while mobile data is
                    // up) is not "offline".
                    if (availableNetworks.isNotEmpty()) return
                    Log.d(TAG, "Network lost — points will buffer locally")
                    serviceScope.launch {
                        try { markNetworkOfflineIfNeeded() } catch (_: Exception) {}
                    }
                }
            }
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "registerNetworkCallback failed: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {}
        networkCallback = null
        availableNetworks.clear()
    }

    /**
     * Authoritative clock-in gate for GeoTrack. Confirms an attendance session
     * is open right now; if it has closed (clock-out) — or was never open (a
     * stale/boot/before-punch start) — we stop buffering and tear the service
     * down so no out-of-window travel is ever recorded or uploaded.
     *
     * Offline-safe: a null result (network/server error) is treated as
     * "unknown" and tracking continues, so a transient outage never drops a
     * legitimate in-window journey. Clock-out itself always happens online, so
     * a real clock-out is detected on the next successful check.
     *
     * @return true to keep running, false if we stopped the service.
     */
    // Elapsed-realtime of the last server "still clocked in?" check.
    private var lastGateCheckAtMs = 0L

    /**
     * Still clocked in? Asked of the server at most every [CLOCK_GATE_INTERVAL_MS]
     * (always on [force], i.e. service start). It used to run on every 30 s
     * sync: two attendance calls back to back, each able to wait 30 s on a
     * stalled mobile connection, all day for every tracked phone (~5,700
     * calls/day each, 140 timeout reports in Mobile → Issues) and holding the
     * point upload behind them. A clock-out on this phone stops tracking
     * directly; this only catches one made elsewhere (web/HR), within minutes.
     */
    private suspend fun enforceClockInGate(force: Boolean = false): Boolean {
        if (clockGateStopped) return false
        if (!isInsideVerifiedAttendanceDay()) {
            stopForClosedAttendance("India attendance day ended")
            return false
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (!force && lastGateCheckAtMs > 0L && nowMs - lastGateCheckAtMs < CLOCK_GATE_INTERVAL_MS) {
            return true
        }
        val open = withTimeoutOrNull(CLOCK_GATE_TIMEOUT_MS) {
            AttendanceTrackingGate.hasOpenSessionNow(session.bearerToken)
        }
        // Unknown (no answer in time): keep tracking, ask again in a minute.
        lastGateCheckAtMs = if (open == null) nowMs - CLOCK_GATE_INTERVAL_MS + 60_000L else nowMs
        if (open == true) session.trackingVerifiedDay = AttendanceDayBoundary.dateKey()
        if (AttendanceTrackingGate.mayContinueTracking(open)) return true
        stopForClosedAttendance("Attendance session closed (clocked out)")
        return false
    }

    private fun isInsideVerifiedAttendanceDay(): Boolean {
        val verifiedDay = verifiedAttendanceDay ?: return false
        return AttendanceDayBoundary.dateKey() == verifiedDay
    }

    /**
     * True once the India date has moved past the day this service verified
     * (MMS-342). The midnight stop below runs on delay(), which pauses in deep
     * sleep, so a dozing phone could wake hours after midnight still "tracking"
     * and queue a night of NETWORK_OFFLINE / tamper reports. False before the
     * day is verified at start-up, so a fresh clock-in is never stopped.
     */
    private fun attendanceDayRolledOver(): Boolean =
        com.manjugroups.m_connect.geotrack.AttendanceTrackingGate.dayRolledOver(
            verifiedAttendanceDay, AttendanceDayBoundary.dateKey(),
        )

    /** Stops tracking instead of queueing a device-state report for a day that has ended. */
    private suspend fun stopIfAttendanceDayEnded(): Boolean {
        if (!attendanceDayRolledOver()) return false
        stopForClosedAttendance("India attendance day ended")
        return true
    }

    private fun scheduleAttendanceDayBoundaryStop() {
        attendanceDayBoundaryJob?.cancel()
        val verifiedDay = verifiedAttendanceDay ?: return
        attendanceDayBoundaryJob = serviceScope.launch {
            delay(AttendanceDayBoundary.millisUntilNextDay())
            if (!clockGateStopped && verifiedAttendanceDay == verifiedDay) {
                stopForClosedAttendance("India attendance day finalized at midnight")
            }
        }
    }

    private suspend fun stopForClosedAttendance(reason: String) {
        if (clockGateStopped) return
        sessionOpen = false
        Log.i(TAG, "$reason — stopping GeoTrack")
        clockGateStopped = true
        queueDirectTrackingEnd(reason)
        // Keep the ended session ID until the direct end request succeeds so
        // offline points and the retry retain their original session identity.
        runCatching {
            session.shouldTrackNow = false
        }
        stopSelf()
    }

    /**
     * Keeps this device's tracking session and clock-in state in step with the
     * server, on a slow cadence.
     *
     * Two production faults come from never re-checking:
     *
     * 1. **"Offline" while the app is open and points keep arriving.** Every
     *    point is stamped with the session id held here at capture time, and
     *    the service derives "online" from that session. Once the server had
     *    ended the session (clock-out elsewhere, attendance day rollover, a
     *    session started on another device), this device kept stamping the dead
     *    id, so each point refreshed "last seen" while forcing the row Offline.
     *    Seen live in production: the live row's session id did not match the
     *    staff member's current active session.
     * 2. **Tracking continuing after clock-out.** A clock-out from the web, a
     *    biometric device or another phone never reached this service, which
     *    only checked attendance at cold start and at the day boundary.
     *
     * @return false when tracking has been stopped and the caller loop must end.
     */
    private suspend fun verifyTrackingStillValid(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastTrackingVerifyAt < TRACKING_VERIFY_INTERVAL_MS) return true
        lastTrackingVerifyAt = now

        // An outage must never stop a live shift: only an authoritative
        // "closed" ends tracking.
        if (AttendanceTrackingGate.hasOpenSessionNow(session.bearerToken) == false) {
            Log.i(TAG, "Attendance closed elsewhere — ending tracking")
            stopForClosedAttendance("attendance_session_closed")
            return false
        }

        val response = runCatching { api.getCurrentTrackingSession(session.bearerToken, staffId = session.staffId?.takeIf { it.isNotBlank() }) }.getOrNull()
        if (response?.success != true) return true
        val active = response.data?.takeIf { it.state.equals("active", ignoreCase = true) }
        val activeId = active?.sessionId?.takeIf { it.isNotBlank() }
        when {
            activeId == null -> {
                // The server has no open session, but this staff member is
                // clocked in: open one so the points being captured right now
                // are attributed to a live session instead of a dead one.
                Log.w(TAG, "No active tracking session on the server — re-opening")
                runCatching { GeoTrackBootstrapSync.sync(this@GeoTrackService, api = api) }
            }
            activeId != session.activeTrackingSessionId -> {
                Log.w(TAG, "Adopting the server's active tracking session")
                session.activeTrackingSessionId = activeId
                session.shouldTrackNow = true
            }
        }
        return true
    }

    private suspend fun queueDirectTrackingEnd(reason: String) {
        val sessionId = session.activeTrackingSessionId ?: return
        val endedAt = System.currentTimeMillis()
        val requestId = "tracking-end-$sessionId"
        val queued = GeoTrackEventQueue.enqueueDistinct(
            context = this,
            eventType = GeoTrackEventQueue.TRACKING_STOP_EVENT_TYPE,
            metadata = buildMap {
                put("sessionId", sessionId)
                put("deviceId", session.trackingDeviceId)
                put("requestId", requestId)
                put("endedAt", endedAt)
                put("reason", reason)
            },
            signature = requestId,
            minIntervalMs = 24 * 60 * 60 * 1000L,
            occurredAt = endedAt,
        )
        if (queued && hasNetwork()) {
            runCatching { GeoTrackEventQueue.flush(this, api, session) }
                .onFailure { Log.w(TAG, "Tracking end sync deferred: ${it.message}") }
        }
    }

    private fun startSyncLoop() {
        syncJob = serviceScope.launch {
            // Immediate gate check at startup — catches a service that came up
            // while already clocked out (stale prefs, boot, biometric gate
            // punch that closed at once, or a pre-clock-in start).
            if (!enforceClockInGate(force = true)) return@launch
            delay(SYNC_INTERVAL_MS)
            while (isActive) {
                try {
                    // Cheap re-check (a pref read + flag compare) each cycle: relax
                    // or restore the GPS request as the shift goes idle/active.
                    reevaluateLocationMode()
                    if (hasNetwork()) {
                        markNetworkOnlineIfNeeded()
                        if (!enforceClockInGate()) break
                        runWithSyncWakeLock {
                            syncPoints()
                            syncEvents()
                        }
                    } else {
                        markNetworkOfflineIfNeeded()
                        Log.d(TAG, "Sync: no network, skipping")
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Never let an unexpected error kill the loop — local buffering
                    // keeps running and we retry next cycle. Store-and-forward must
                    // survive ANY single-cycle failure (permission, network, DB…);
                    // the data stays queued locally until a cycle succeeds.
                    consecutiveSyncFailures++
                    Log.e(TAG, "Sync cycle error (continuing): ${e.message}", e)
                }
                // Adaptive delay: back off hard while sync is failing, ease off
                // during an idle+still shift, otherwise the normal cadence.
                val delay = when {
                    consecutiveSyncFailures > 0 -> {
                        val backoff = SYNC_INTERVAL_MS * minOf(consecutiveSyncFailures, MAX_SYNC_RETRIES)
                        Log.d(TAG, "Sync backoff: ${backoff}ms (failures=$consecutiveSyncFailures)")
                        backoff
                    }
                    lowPowerLocationMode -> IDLE_SYNC_INTERVAL_MS
                    else -> SYNC_INTERVAL_MS
                }
                delay(delay)
            }
        }
    }

    private suspend fun syncEvents() {
        try {
            val flushed = GeoTrackEventQueue.flush(this, api, session)
            if (flushed > 0) Log.i(TAG, "Event sync OK: $flushed pushed")
        } catch (e: Exception) {
            Log.w(TAG, "Event sync failed: ${e.message}")
        }
    }

    private suspend fun syncPoints() {
        val result = GeoTrackPointFlusher.flush(
            context = this,
            api = api,
            session = session,
            maxBatches = MAX_BATCHES_PER_SYNC,
        )
        if (result.flushedPoints > 0) {
            pointsSynced.addAndGet(result.flushedPoints)
            Log.i(TAG, "Sync OK: ${result.flushedPoints} points across ${result.batches} batches (total saved: ${pointsSynced.get()})")
        }
        if (result.hadFailure) {
            consecutiveSyncFailures++
            Log.e(TAG, "Sync FAILED: ${result.lastError} (failures=$consecutiveSyncFailures)")
        } else if (result.flushedPoints > 0 || result.batches > 0) {
            consecutiveSyncFailures = 0
        }
        // The ACTIVE session id being unknown to the server means tracking is
        // genuinely broken (deleted doc / foreign deployment) — stop, exactly
        // like the old behaviour. Stale-session batches failing must NOT kill
        // live tracking; the flusher keeps them buffered and moves on.
        if (result.activeSessionInvalid) {
            Log.e(TAG, "Active tracking session rejected by server — stopping")
            session.shouldTrackNow = false
            session.activeTrackingSessionId = null
            stopSelf()
        }
    }

    // ── Heartbeat ──

    private fun startHeartbeatLoop() {
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                if (!isInsideVerifiedAttendanceDay()) {
                    stopForClosedAttendance("India attendance day ended")
                    break
                }
                if (!verifyTrackingStillValid()) break
                // Self-heal the ongoing permission alert every tick: clears it
                // the moment the staff grants the last missing permission, and
                // re-posts it if the OS dropped it (Android 14+ can).
                runCatching { refreshPermissionNotification() }
                val battery = getBatteryLevel()
                val sessionId = session.activeTrackingSessionId
                val deviceId = session.trackingDeviceId
                val tickAt = System.currentTimeMillis()
                val airplane = isAirplaneModeOn()
                val locEnabled = isLocationEnabled()
                val heartbeatRequestId = heartbeatRequestId(tickAt)
                val tickContext = session.trackingContext()
                // Catch a flight-mode / location-off change whose broadcast we
                // missed. reportTamper de-dupes, so re-reporting the same state
                // is cheap and a genuine repeat still fires.
                emitTamperOnStateChange(airplane, locEnabled)
                try {
                    runWithSyncWakeLock {
                        api.heartbeat(
                            token = session.bearerToken,
                            idempotencyKey = heartbeatRequestId,
                            body = HeartbeatRequest(
                                sessionId = sessionId,
                                deviceId = deviceId,
                                requestId = heartbeatRequestId,
                                deviceSequence = tickAt,
                                batteryPct = battery,
                                appVersion = BuildConfig.VERSION_NAME,
                                recordedAt = tickAt,
                                airplaneMode = airplane,
                                locationEnabled = locEnabled,
                                networkAvailable = hasNetwork(),
                                permissionState = trackingPermissionState(),
                                movementMode = lastActivity,
                                trackingActive = true,
                                backgroundRestricted = isBackgroundRestricted(),
                                contextType = tickContext.contextType,
                                contextId = tickContext.contextId,
                            )
                        )
                    }
                    Log.d(TAG, "Heartbeat OK (battery=${battery}%)")
                } catch (e: Exception) {
                    Log.w(TAG, "Heartbeat failed: ${e.message} — queueing for replay")
                    // Persist the heartbeat snapshot so a tunnel /
                    // building dead-zone doesn't lose battery + uptime
                    // visibility for that window. The sync loop +
                    // network-callback replay it via the same flush
                    // path used for tamper events; the server then has
                    // a complete heartbeat history with no gaps — now WITH the
                    // device state so a flight-mode gap is attributable.
                    runCatching {
                        GeoTrackEventQueue.enqueue(
                            context = this@GeoTrackService,
                            eventType = GeoTrackEventQueue.HEARTBEAT_EVENT_TYPE,
                            metadata = buildMap {
                                if (sessionId != null) put("sessionId", sessionId)
                                if (deviceId != null) put("deviceId", deviceId)
                                put("requestId", heartbeatRequestId)
                                if (battery != null) put("batteryPct", battery)
                                put("appVersion", BuildConfig.VERSION_NAME)
                                put("airplaneMode", airplane)
                                put("locationEnabled", locEnabled)
                                put("networkAvailable", hasNetwork())
                                put("permissionState", trackingPermissionState())
                                put("movementMode", lastActivity)
                                put("trackingActive", true)
                                put("backgroundRestricted", isBackgroundRestricted())
                                put("contextType", tickContext.contextType)
                                tickContext.contextId?.let { put("contextId", it) }
                            },
                            occurredAt = tickAt,
                        )
                    }
                }
                lastHeartbeatAt = tickAt
                // Wait AFTER sending — the first tick now fires at loop start, so
                // a freshly (re)started service marks the staffer online within
                // seconds instead of after a full interval.
                awaitNextHeartbeat()
            }
        }
    }

    /**
     * Waits until the next heartbeat is due.
     *
     * This used to be a plain `delay(75s)`. Coroutine delays run on the
     * monotonic clock, which stops while the CPU is suspended — and with no
     * session-long wakelock (removed for battery), a still phone with the
     * screen off suspends for many minutes. Heartbeats stopped, the geo
     * service raised HEARTBEAT_MISSED after 5 minutes, and the web timeline
     * showed that as "Network Offline" for a phone with a working network.
     *
     * Now the wait is measured on the wall clock and can be cut short by the
     * heartbeat alarm (allowed to fire while idle) or by a location fix.
     */
    private suspend fun awaitNextHeartbeat() {
        scheduleHeartbeatAlarm()
        while (true) {
            val remaining = HEARTBEAT_INTERVAL_MS - (System.currentTimeMillis() - lastHeartbeatAt)
            if (remaining <= HEARTBEAT_EARLY_SLACK_MS) return
            withTimeoutOrNull(remaining) { heartbeatWake.receive() } ?: return
        }
    }

    private fun heartbeatAlarmIntent(): PendingIntent =
        PendingIntent.getService(
            this,
            HEARTBEAT_ALARM_REQUEST_CODE,
            Intent(this, GeoTrackService::class.java).setAction(ACTION_HEARTBEAT_TICK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /**
     * Inexact but allowed in Doze, so it needs no exact-alarm permission. In
     * deep idle Android spaces these out (roughly every 9+ minutes); the
     * location-fix wake covers the time in between.
     */
    private fun scheduleHeartbeatAlarm() {
        runCatching {
            val am = getSystemService(ALARM_SERVICE) as AlarmManager
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + HEARTBEAT_INTERVAL_MS,
                heartbeatAlarmIntent(),
            )
        }.onFailure { Log.w(TAG, "Heartbeat alarm not scheduled: ${it.message}") }
    }

    private fun cancelHeartbeatAlarm() {
        runCatching {
            (getSystemService(ALARM_SERVICE) as AlarmManager).cancel(heartbeatAlarmIntent())
        }
    }

    private fun onHeartbeatAlarm() {
        // The alarm's own wake window ends when onStartCommand returns; hold the
        // CPU just long enough for the loop to pick the tick up and send.
        runCatching {
            (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MConnect::HeartbeatTick")
                .acquire(HEARTBEAT_TICK_WAKELOCK_MS)
        }
        heartbeatWake.trySend(Unit)
    }

    // ── DB Cleanup Loop ──

    private fun startCleanupLoop() {
        cleanupJob = serviceScope.launch {
            delay(60_000) // Wait 1 min after start
            while (isActive) {
                try {
                    val now = System.currentTimeMillis()
                    // Sent points: standard 7-day retention (the server
                    // already has these — no point keeping them locally).
                    db.locationPointDao().deleteSentOlderThan(now - MAX_POINT_AGE_MS)
                    // Unsent points: keep MUCH longer (30 days) so a
                    // multi-day offline period — staff on a field trip
                    // with no signal — doesn't lose the journey before
                    // the device reconnects. The 30d safety cap stops
                    // genuinely abandoned local DBs from growing
                    // unbounded if the device is never recovered.
                    db.locationPointDao().deleteUnsentOlderThan(now - MAX_UNSENT_POINT_AGE_MS)
                    // Pending events (queued heartbeats/tamper) get the same
                    // 30-day retention as unsent points — they're the battery
                    // and uptime history of the exact same offline window, so
                    // purging them at 7 days lost part of the journey record.
                    db.pendingGeoTrackEventDao().deleteOlderThan(now - MAX_UNSENT_POINT_AGE_MS)
                    Log.d(TAG, "Cleanup: purged sent>${MAX_POINT_AGE_MS / 86_400_000L}d, unsent>${MAX_UNSENT_POINT_AGE_MS / 86_400_000L}d")
                } catch (e: Exception) {
                    Log.w(TAG, "Cleanup failed: ${e.message}")
                }
                delay(6 * 60 * 60 * 1000) // Every 6 hours
            }
        }
    }

    // ── Notification ──
    //
    // Built by TrackingNotification and adapts to the staff's current field
    // activity. There is still NO periodic update loop (the old per-minute
    // rewrite woke the CPU + hit the DB every tick): the content is refreshed
    // event-driven — a flow calls TrackingNotification.refresh() when the
    // activity changes — and the live elapsed timer is rendered by the OS
    // chronometer, so it ticks without any wakeups from us.

    // ── Tamper ──

    @SuppressLint("MissingPermission")
    /**
     * Report a tamper when flight-mode or the master location toggle changed
     * since we last reported it — a safety net for a system broadcast we missed
     * (app killed + restarted, or toggled while backgrounded), and the way a
     * device that STARTED in flight mode / with location off gets flagged as
     * tampering instead of a plain "heartbeat missed". On the very first tick
     * only the tamper state (airplane ON / location OFF) is surfaced, so a
     * normal start doesn't spam "airplane off".
     */
    private suspend fun emitTamperOnStateChange(airplane: Boolean, locationEnabled: Boolean) {
        onAirplaneModeState(airplane, System.currentTimeMillis(), firstCheck = lastAirplaneReported == null)
        val firstLoc = lastLocationEnabledReported == null
        if (lastLocationEnabledReported != locationEnabled) {
            lastLocationEnabledReported = locationEnabled
            if (!firstLoc || !locationEnabled) {
                reportTamper(if (locationEnabled) "LOCATION_ENABLED" else "LOCATION_DISABLED")
            }
        }
    }

    private suspend fun reportTamper(eventType: String, occurredAt: Long = System.currentTimeMillis()) {
        if (stopIfAttendanceDayEnded()) return
        try {
            val throttled = eventType == "GPS_DISABLED" ||
                eventType == "AIRPLANE_MODE_ON" ||
                eventType == "GPS_ENABLED" ||
                eventType == "AIRPLANE_MODE_OFF" ||
                eventType == "LOCATION_DISABLED" ||
                eventType == "LOCATION_ENABLED"
            val queued = if (throttled) {
                GeoTrackEventQueue.enqueueDistinct(
                    this,
                    eventType,
                    buildEventMetadata(),
                    signature = "tamper_$eventType",
                    // Report IMMEDIATELY. The 15s window only collapses the
                    // duplicate system broadcasts a single toggle emits (Android
                    // fires PROVIDERS_CHANGED / AIRPLANE_MODE_CHANGED more than
                    // once) — the FIRST event still fires + syncs instantly, and
                    // a real repeat later in the shift is NOT suppressed. (Was
                    // 6h, which is why the RO wasn't being told.)
                    minIntervalMs = 15 * 1000L,
                    occurredAt = occurredAt,
                )
            } else {
                GeoTrackEventQueue.enqueue(this, eventType, buildEventMetadata(), occurredAt)
                true
            }
            Log.i(TAG, "Tamper queued=$queued: $eventType")
            if (queued && hasNetwork()) syncEvents()
        } catch (e: Exception) {
            Log.w(TAG, "Tamper queue failed: ${e.message}")
        }
    }

    private fun heartbeatRequestId(recordedAt: Long): String {
        val deviceId = session.trackingDeviceId ?: "android"
        return "heartbeat-$deviceId-$recordedAt"
    }

    private suspend fun queuePermissionHealthEvents(hasFine: Boolean, hasBackground: Boolean) {
        // One list, computed in one place. This used to be a third hand-written
        // copy of the same conditions; the copies drifted and that is what let a
        // phone sit all day being told nothing. Parameters are kept because the
        // caller already has them and the signature is part of the call site.
        val missing = com.manjugroups.m_connect.geotrack.BackgroundPermissionsGateDialog
            .missingPermissionKeys(this)

        // Immediate, offline-capable heads-up to the staff so they can fix it
        // and resume normal signal transfer. Posts the ongoing red alert for
        // the full missing set (same set the in-app gate enforces) so the
        // notification and the gate agree and clear together.
        com.manjugroups.m_connect.notifications.PermissionAlertNotification.update(this, missing)
        if (missing.isEmpty()) return

        val missingKey = missing.sorted().joinToString("_")
        val queued = GeoTrackEventQueue.enqueueDistinct(
            this,
            "PERMISSION_MISSING",
            buildEventMetadata() + ("missingPermissions" to missing.joinToString(",")),
            signature = "permission_missing_$missingKey",
        )
        if (queued && hasNetwork()) syncEvents()
    }

    /**
     * Post-or-clear ONLY the ongoing permission alert, cheaply and idempotently
     * (a few permission reads + one notify/cancel; no DB, no network, no event
     * enqueue). Called each heartbeat so the red alert self-heals: it comes
     * back if the OS drops it and, crucially, disappears the moment the staff
     * grants the last missing permission mid-shift.
     */
    private fun refreshPermissionNotification() {
        // Same single source as the gate and the bootstrap sync.
        val missing = com.manjugroups.m_connect.geotrack.BackgroundPermissionsGateDialog
            .missingPermissionKeys(this)
        com.manjugroups.m_connect.notifications.PermissionAlertNotification.update(this, missing)
    }

    @SuppressLint("MissingPermission")
    private suspend fun buildEventMetadata(): Map<String, Any?> {
        val metadata = mutableMapOf<String, Any?>(
            "batteryPct" to getBatteryLevel(),
            "networkType" to getNetworkType(),
            "gpsEnabled" to isGpsEnabled(),
            "airplaneMode" to isAirplaneModeOn(),
            "backgroundLocationPermission" to hasBackgroundLocationPermission(),
            "activityRecognitionPermission" to hasActivityRecognitionPermission(),
            "batteryOptimizationIgnored" to isIgnoringBatteryOptimizations(),
        )
        try {
            val loc = suspendCancellableCoroutine<Location?> { cont ->
                fusedClient.lastLocation
                    .addOnSuccessListener { loc -> cont.resume(loc, null) }
                    .addOnFailureListener { cont.resume(null, null) }
            }
            if (loc != null) {
                metadata["lat"] = loc.latitude
                metadata["lng"] = loc.longitude
                metadata["accuracy"] = loc.accuracy
            }
        } catch (_: Exception) {}
        return metadata
    }

    /**
     * Synchronous variant of buildEventMetadata for events that must be
     * captured without awaiting anything (e.g. DEVICE_SHUTDOWN, where the
     * process is being torn down). Skips the fused last-location await; keeps
     * the battery/network/gps/airplane snapshot.
     */
    private fun buildEventMetadataQuick(): Map<String, Any?> = mapOf(
        "batteryPct" to getBatteryLevel(),
        "networkType" to getNetworkType(),
        "gpsEnabled" to isGpsEnabled(),
        "airplaneMode" to isAirplaneModeOn(),
        "backgroundLocationPermission" to hasBackgroundLocationPermission(),
        "activityRecognitionPermission" to hasActivityRecognitionPermission(),
        "batteryOptimizationIgnored" to isIgnoringBatteryOptimizations(),
    )

    private suspend fun markNetworkOfflineIfNeeded() {
        val now = System.currentTimeMillis()
        if (!offlineStartedAt.compareAndSet(0L, now)) return
        // Report only an outage that lasts; stamp it with when it began.
        serviceScope.launch {
            delay(NETWORK_OFFLINE_CONFIRM_MS)
            if (offlineStartedAt.get() != now || hasNetwork()) return@launch
            // Flight mode is the reason; it is reported as such.
            if (isAirplaneModeOn()) {
                offlineStartedAt.compareAndSet(now, 0L)
                return@launch
            }
            try { reportNetworkOffline(now) } catch (_: Exception) {}
        }
    }

    private suspend fun reportNetworkOffline(now: Long) {
        if (stopIfAttendanceDayEnded()) return
        offlineReported.set(true)
        GeoTrackEventQueue.enqueueDistinct(
            this,
            "NETWORK_OFFLINE",
            mapOf(
                "batteryPct" to getBatteryLevel(),
                "gpsEnabled" to isGpsEnabled(),
                "airplaneMode" to isAirplaneModeOn(),
            ),
            signature = "network_offline",
            minIntervalMs = 30 * 60 * 1000L,
            occurredAt = now,
        )
    }

    private suspend fun markNetworkOnlineIfNeeded() {
        val startedAt = offlineStartedAt.getAndSet(0L)
        if (startedAt <= 0L) return
        // A blip that never became a reported outage needs no "back online".
        if (!offlineReported.getAndSet(false)) return
        if (stopIfAttendanceDayEnded()) return
        val now = System.currentTimeMillis()
        GeoTrackEventQueue.enqueue(
            this,
            "NETWORK_ONLINE",
            mapOf(
                "offlineStartedAt" to startedAt,
                "offlineEndedAt" to now,
                "offlineDurationMs" to (now - startedAt),
                "batteryPct" to getBatteryLevel(),
                "gpsEnabled" to isGpsEnabled(),
                "airplaneMode" to isAirplaneModeOn(),
            ),
            occurredAt = now,
        )
    }

    // ── Receivers ──

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerReceivers() {
        // Device power-off: ACTION_SHUTDOWN is the standard signal; the
        // QUICKBOOT_POWEROFF actions cover OEM "fast shutdown" paths (HTC/
        // Samsung/others) that skip ACTION_SHUTDOWN. These are protected
        // system broadcasts, so a dynamically-registered NOT_EXPORTED receiver
        // is the only reliable way to catch them (manifest receivers are not
        // delivered for shutdown).
        val shutdownFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SHUTDOWN)
            addAction("android.intent.action.QUICKBOOT_POWEROFF")
            addAction("com.htc.intent.action.QUICKBOOT_POWEROFF")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(airplaneReceiver, IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED), RECEIVER_NOT_EXPORTED)
            registerReceiver(gpsReceiver, IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION), RECEIVER_NOT_EXPORTED)
            registerReceiver(shutdownReceiver, shutdownFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(airplaneReceiver, IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED))
            registerReceiver(gpsReceiver, IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION))
            registerReceiver(shutdownReceiver, shutdownFilter)
        }
    }

    private fun unregisterReceivers() {
        try { unregisterReceiver(airplaneReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(gpsReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(shutdownReceiver) } catch (_: Exception) {}
    }

    // ── Notification ──

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Location Tracking", NotificationManager.IMPORTANCE_LOW)
            ch.description = "M-Connect field tracking"
            ch.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    // ── Utils ──

    private fun getBatteryLevel(): Int =
        (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    private fun isAirplaneModeOn(): Boolean =
        Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

    private fun isGpsEnabled(): Boolean =
        (getSystemService(LOCATION_SERVICE) as LocationManager).isProviderEnabled(LocationManager.GPS_PROVIDER)

    /** The device's MASTER location toggle — turning "Location" off in Quick
     *  Settings, distinct from just the GPS provider. This is the "location
     *  turned off" the RO cares about for tamper. */
    private fun isLocationEnabled(): Boolean {
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    private fun hasBackgroundLocationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun hasActivityRecognitionPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            checkSelfPermission(android.Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun isIgnoringBatteryOptimizations(): Boolean =
        (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun getNetworkType(): String {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return "none") ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
    }

    private fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val results = FloatArray(1)
        Location.distanceBetween(lat1, lng1, lat2, lng2, results)
        return results[0]
    }

    /** Whether the PHONE has internet — not whether Android lets this app use it right now. */
    private fun hasNetwork(): Boolean {
        if (networkCallback != null) return availableNetworks.isNotEmpty()
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun trackingPermissionState(): String = when {
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
            "fine_location_missing"
        !hasBackgroundLocationPermission() -> "background_location_missing"
        else -> "granted"
    }

    private fun isBackgroundRestricted(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            (getSystemService(ACTIVITY_SERVICE) as ActivityManager).isBackgroundRestricted
}
