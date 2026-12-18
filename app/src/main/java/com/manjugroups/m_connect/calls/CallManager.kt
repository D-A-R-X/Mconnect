package com.manjugroups.m_connect.calls

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.gson.JsonElement
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.MobileDialerConfigResponse
import com.manjugroups.m_connect.notifications.DialerEvent
import com.manjugroups.m_connect.notifications.MobileDialerApiCoordinator
import com.manjugroups.m_connect.notifications.ModernDialerCallController
import com.manjugroups.m_connect.notifications.ModernDialerCallService
import com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge
import com.manjugroups.m_connect.telecaller.core.TelecallerCore
import com.manjugroups.m_connect.telecaller.core.TelecallerCoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A lead call from My Work / lead detail. */
data class LeadCallRequest(
    val leadId: String?,
    val knownPhone: String?,
    val displayName: String? = null,
    val purpose: CallPurpose? = null,
    val allowSimFallback: Boolean = true,
)

/**
 * Single coordinator for every Mconnect-line call: CallStyle notifications,
 * phoneCall/microphone foreground service, Telecom, proximity, purpose tagging,
 * and live transcript.
 */
object CallManager {
    private const val TAG = "CallManager"
    private const val RESET_DELAY_MS = 1_500L
    private const val TARGET_TIMEOUT_MS = 8_000L
    private const val ANSWER_TIMEOUT_MS = 45_000L
    private const val PREPARE_TIMEOUT_MS = 25_000L
    private const val PENDING_TTL_MS = 10 * 60_000L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    private val _state = MutableStateFlow(CallSnapshot())
    val state: StateFlow<CallSnapshot> = _state.asStateFlow()

    /** My Work Recents listens to call start / end transitions here. */
    @Volatile var transitionObserver: ((previous: CallSnapshot, next: CallSnapshot) -> Unit)? = null

    private val _dialerCallId = MutableStateFlow<Pair<Long, String>?>(null)
    val dialerCallId: StateFlow<Pair<Long, String>?> = _dialerCallId.asStateFlow()

    private val transcriptBuffer = TranscriptBuffer()
    private val _transcript = MutableStateFlow(TranscriptState())
    val transcript: StateFlow<TranscriptState> = _transcript.asStateFlow()

    @Volatile private var appContext: Context? = null
    @Volatile private var listening = false
    @Volatile private var pendingExpected: LeadCallRequest? = null
    @Volatile private var pendingExpectedAt: Long = 0

    @Volatile private var incomingData: Map<String, String>? = null
    @Volatile private var incomingPostedSession = -1L
    private var purposeIntent: PurposeIntent? = null
    private var pendingAnswerConfig: MobileDialerConfigResponse? = null
    private class PreparedCall(val request: LeadCallRequest, val config: MobileDialerConfigResponse, val initiatingToken: String)
    private var pendingPlace: PreparedCall? = null
    private val missedPostedFor = mutableSetOf<String>()
    private val finishedCallIds: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet())
    private val proximity = ProximityLock()

    @Volatile var agentStatus: String? = null
        private set

    @Volatile var serviceInForeground = false
        internal set
    @Volatile var serviceRunning = false
        internal set

    private val ringTimeout = Runnable {
        dispatch(CallInput.RingTimeout(_state.value.serverCallId, now()))
    }

    private val bridgeListener: (DialerEvent) -> Unit = { event -> onMain { onBridgeEvent(event) } }

    private fun now() = System.currentTimeMillis()

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
        attach()
    }

    fun attach() {
        if (!listening) {
            synchronized(this) {
                if (!listening) {
                    ModernDialerWebViewBridge.addListener(bridgeListener)
                    listening = true
                }
            }
        }
    }

    /** Optional hint for DialerFragment-originated outgoing calls so My Work matches them. */
    fun expect(request: LeadCallRequest, now: Long = System.currentTimeMillis()) {
        pendingExpected = request
        pendingExpectedAt = now
    }

    private fun onMain(block: () -> Unit) {
        val looper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (looper == null || Looper.myLooper() == looper) block() else main.post(block)
    }

    private fun dispatch(input: CallInput) = onMain {
        val old = _state.value
        val new = CallStateMachine.reduce(old, input)
        if (new == old) return@onMain
        _state.value = new
        runCatching { transitionObserver?.invoke(old, new) }
        if (new.sessionId != old.sessionId) {
            transcriptBuffer.reset()
            _transcript.value = TranscriptState()
        }
        if (appContext != null) {
            holdSoftphone(new)
            CallEffects.between(old, new).forEach { effect ->
                runCatching { run(effect, new) }.onFailure { Log.w(TAG, "call effect $effect failed", it) }
            }
            if (new.phase != old.phase || new.sessionId != old.sessionId) scheduleWatchdog(new)
        }
    }

    private var holdingSoftphone = false

    private fun holdSoftphone(snapshot: CallSnapshot) {
        val wanted = snapshot.isLive && snapshot.phase != CallPhase.RINGING
        if (wanted && !holdingSoftphone) {
            holdingSoftphone = true
            ModernDialerWebViewBridge.acquireScreen()
        } else if (!wanted && holdingSoftphone) {
            holdingSoftphone = false
            ModernDialerWebViewBridge.releaseScreen()
        }
    }

    private fun scheduleWatchdog(snapshot: CallSnapshot) {
        val limit = when (snapshot.phase) {
            CallPhase.ANSWERING -> ANSWER_TIMEOUT_MS
            CallPhase.PREPARING -> PREPARE_TIMEOUT_MS
            else -> return
        }
        val session = snapshot.sessionId
        val phase = snapshot.phase
        main.postDelayed({
            val current = _state.value
            if (current.sessionId == session && current.phase == phase) {
                if (ModernDialerWebViewBridge.hasActiveCall()) ModernDialerWebViewBridge.hangup()
                dispatch(CallInput.Failed("Call didn't connect. Check your network and try again.", now()))
            }
        }, limit)
    }

    private fun run(effect: CallEffect, snapshot: CallSnapshot) {
        val ctx = appContext ?: return
        when (effect) {
            CallEffect.ShowBridgeIncoming -> {
                CallNotifications.postBridgeIncoming(ctx, snapshot)
                runCatching { ctx.startActivity(InCallActivity.intent(ctx, InCallActivity.ACTION_SHOW)) }
            }
            CallEffect.CancelBridgeIncoming -> CallNotifications.cancelBridgeIncoming(ctx)
            CallEffect.PostIncomingNotification -> postIncoming(ctx, snapshot, ringing = true)
            CallEffect.CancelIncomingNotification -> {
                main.removeCallbacks(ringTimeout)
                ModernDialerCallController.clearIncoming(ctx)
            }
            CallEffect.ReportIncomingToTelecom -> TelecomCallAdapter.reportIncoming(ctx, snapshot)
            CallEffect.ScheduleRingTimeout -> {
                main.removeCallbacks(ringTimeout)
                main.postDelayed(ringTimeout, ModernDialerCallController.timeoutMillis(snapshot.ringExpiresAt))
            }
            CallEffect.CallBecameActive -> TelecomCallAdapter.onCallActive(ctx, snapshot)
            CallEffect.UpdateOngoingNotification -> refreshOngoing(ctx, snapshot)
            CallEffect.UpdateProximity -> proximity.update(ctx, snapshot)
            is CallEffect.TelecomHold -> TelecomCallAdapter.setHeld(snapshot.sessionId, effect.held)
            is CallEffect.CallEnded -> {
                main.removeCallbacks(ringTimeout)
                snapshot.serverCallId?.let { id ->
                    finishedCallIds.add(id)
                    while (finishedCallIds.size > 20) finishedCallIds.remove(finishedCallIds.first())
                }
                pendingPlace = null
                pendingAnswerConfig = null
                TelecomCallAdapter.disconnect(snapshot.sessionId, effect.reason)
                ModernDialerCallController.clearCallNotifications(ctx)
                runCatching { ctx.stopService(Intent(ctx, ModernDialerCallService::class.java)) }
            }
            CallEffect.PostMissedCall -> {
                val key = snapshot.serverCallId ?: "session-${snapshot.sessionId}"
                if (missedPostedFor.add(key)) CallNotifications.postMissed(ctx, snapshot.title, snapshot.number)
            }
            CallEffect.ScheduleReset -> {
                val session = snapshot.sessionId
                main.postDelayed({ dispatch(CallInput.Reset(session)) }, RESET_DELAY_MS)
            }
        }
    }

    private fun refreshOngoing(ctx: Context, snapshot: CallSnapshot) {
        when {
            serviceInForeground -> CallNotifications.postOngoing(ctx, snapshot, callStyle = true)
            snapshot.isLive -> CallNotifications.postOngoing(ctx, snapshot, callStyle = false)
        }
    }

    private fun postIncoming(ctx: Context, snapshot: CallSnapshot, ringing: Boolean) {
        val data = incomingData ?: return
        if (ringing && incomingPostedSession == snapshot.sessionId) return
        incomingPostedSession = snapshot.sessionId
        ModernDialerCallController.showIncomingCall(ctx, data, ringing = ringing)
    }

    // ── Incoming ─────────────────────────────────────────────────────────

    fun onIncomingPush(context: Context, data: Map<String, String>) {
        init(context)
        val callId = ModernDialerCallController.callIdOf(data) ?: return
        val expiresAt = data["expiresAt"]
        if (ModernDialerCallController.isExpired(expiresAt)) {
            ModernDialerCallController.clearIncoming(context)
            return
        }
        val current = _state.value
        if (callId in finishedCallIds) return
        if (current.isLive && current.serverCallId == callId) {
            incomingData = data
            dispatch(
                CallInput.IncomingPush(
                    serverCallId = callId,
                    eventId = data["eventId"] ?: data["event_id"],
                    number = data["fromNumber"] ?: data["from"] ?: data["callerNumber"],
                    displayName = ModernDialerCallController.callerNameOf(data),
                    expiresAt = expiresAt,
                    now = now(),
                ),
            )
            return
        }
        val busyWithAnother = current.isLive && current.serverCallId != callId &&
            !(current.phase == CallPhase.RINGING && current.source == CallSource.BRIDGE)
        if (busyWithAnother) {
            ModernDialerCallController.showIncomingCall(context, data, ringing = false)
            return
        }
        incomingData = data
        val nextSession = if (current.isLive) current.sessionId else current.sessionId + 1
        incomingPostedSession = nextSession
        ModernDialerCallController.showIncomingCall(context, data, ringing = true)
        dispatch(
            CallInput.IncomingPush(
                serverCallId = callId,
                eventId = data["eventId"] ?: data["event_id"],
                number = data["fromNumber"] ?: data["from"] ?: data["callerNumber"],
                displayName = ModernDialerCallController.callerNameOf(data),
                expiresAt = expiresAt,
                now = now(),
            ),
        )
    }

    fun onEndedPush(context: Context, data: Map<String, String>) {
        init(context)
        dispatch(
            CallInput.RemoteEnded(
                serverCallId = ModernDialerCallController.callIdOf(data),
                answeredElsewhere = EndedPushPolicy.answeredElsewhere(data),
                now = now(),
            ),
        )
    }

    fun onRingNotificationTimedOut(context: Context, callId: String?, title: String?, number: String?) {
        init(context)
        onMain {
            val current = _state.value
            when {
                current.phase == CallPhase.RINGING -> dispatch(CallInput.RingTimeout(callId, now()))
                current.phase == CallPhase.IDLE && callId != null && missedPostedFor.add(callId) ->
                    CallNotifications.postMissed(context.applicationContext, title ?: number ?: "Incoming call", number)
            }
        }
    }

    fun onPickupAccepted(activity: Activity, source: Intent, config: MobileDialerConfigResponse) {
        init(activity)
        val callId = source.getStringExtra(ModernDialerCallController.EXTRA_CALL_ID)
        if (!_state.value.isLive && callId != null) {
            dispatch(
                CallInput.IncomingPush(
                    serverCallId = callId,
                    eventId = source.getStringExtra(ModernDialerCallController.EXTRA_EVENT_ID),
                    number = source.getStringExtra(ModernDialerCallController.EXTRA_FROM_NUMBER),
                    displayName = source.getStringExtra(ModernDialerCallController.EXTRA_DISPLAY_NAME),
                    expiresAt = null,
                    now = now(),
                ),
            )
            incomingPostedSession = _state.value.sessionId
        }
        dispatch(CallInput.AnswerRequested)
        pendingAnswerConfig = config
        startCallService(activity)
        activity.startActivity(InCallActivity.intent(activity, InCallActivity.ACTION_CONNECT))
    }

    fun connectAnsweredCall(activity: Activity): Boolean {
        val config = pendingAnswerConfig ?: return false
        pendingAnswerConfig = null
        ModernDialerWebViewBridge.ensureLoaded(activity, config)
        ModernDialerWebViewBridge.pickup()
        return true
    }

    fun onDeclined() = dispatch(CallInput.Declined(now()))

    fun answerFromCallScreen(activity: Activity): Boolean {
        init(activity)
        val current = _state.value
        if (current.phase != CallPhase.RINGING || current.direction != CallDirection.INCOMING) return false
        return when (current.source) {
            CallSource.BRIDGE -> {
                CallNotifications.cancelBridgeIncoming(activity)
                ModernDialerWebViewBridge.adoptWindow(activity)
                onInAppPickup(activity)
                ModernDialerWebViewBridge.pickup()
                true
            }
            CallSource.PUSH -> {
                val data = incomingData ?: return false
                activity.startActivity(
                    ModernDialerCallController.intentFor(activity, data, ModernDialerCallController.ACTION_PICKUP),
                )
                true
            }
            else -> false
        }
    }

    fun onInAppPickup(context: Context) {
        init(context)
        dispatch(CallInput.AnswerRequested)
        startCallService(context)
    }

    // ── Outgoing ─────────────────────────────────────────────────────────

    fun trackOutgoing(context: Context, number: String, purpose: CallPurpose?, route: CallAudioRoute) {
        init(context)
        onMain {
            if (_state.value.isLive) return@onMain
            dispatch(CallInput.RouteChanged(route))
            dispatch(CallInput.OutgoingDial(number, null, purpose, CallSource.APP, now()))
            purposeIntent = purpose?.let {
                PurposeIntent(it, CallPurposeAttribution.toDialableDigits(number), SessionManager(context).token)
            }
            startCallService(context)
        }
    }

    fun syncWithBridge() = onMain {
        val current = _state.value
        if (current.isLive && current.phase != CallPhase.RINGING && current.phase != CallPhase.PREPARING &&
            !ModernDialerWebViewBridge.hasActiveCall()
        ) {
            dispatch(CallInput.Ended(CallInput.EndKind.NORMAL, null, now()))
        }
    }

    fun onSessionChanged() = onMain {
        pendingPlace = null
        pendingAnswerConfig = null
        purposeIntent = null
        if (_state.value.isLive) dispatch(CallInput.Ended(CallInput.EndKind.NORMAL, null, now()))
    }

    fun startLeadCall(activity: Activity, request: LeadCallRequest, config: MobileDialerConfigResponse): String? {
        init(activity)
        val initiatingToken = SessionManager(activity).token?.takeIf { it.isNotBlank() } ?: return "Please sign in again"
        if (!OutboundDialerAccess.permits(config, initiatingToken)) return OutboundDialerAccess.DENIED
        val current = _state.value
        if (current.isLive) {
            activity.startActivity(InCallActivity.intent(activity, InCallActivity.ACTION_SHOW))
            return "Another call is already in progress"
        }
        if (agentStatus == "break") return "You are on break. Switch to Available in the Dialer, then call."
        if (ModernDialerWebViewBridge.isLineInUseElsewhere()) return "The line is in use elsewhere. Sign out of the web dialer, then check the line on this phone."
        if (ModernDialerWebViewBridge.hasActiveCall()) return "Another dialer call is already active"
        if (!OutboundDialerAccess.admit(config, initiatingToken) {
            dispatch(CallInput.OutgoingPrepare(request.knownPhone, request.displayName, request.purpose, request.leadId, now()))
            pendingPlace = PreparedCall(request, config, initiatingToken)
            startCallService(activity)
            activity.startActivity(InCallActivity.intent(activity, InCallActivity.ACTION_PLACE))
        }) return OutboundDialerAccess.DENIED
        return null
    }

    fun placePreparedCall(activity: Activity): Boolean {
        val prepared = pendingPlace ?: return false
        val request = prepared.request
        val config = prepared.config
        pendingPlace = null
        val session = _state.value.sessionId
        val initiatingToken = prepared.initiatingToken
        val ctx = activity.applicationContext
        if (SessionManager(ctx).token != initiatingToken || !OutboundDialerAccess.permits(config, initiatingToken)) {
            dispatch(CallInput.Failed("Session changed. Please try again.", now()))
            return false
        }
        ModernDialerWebViewBridge.ensureLoaded(activity, config)
        scope.launch {
            fun failIfCurrent(message: String) {
                val current = _state.value
                if (current.sessionId == session && current.phase == CallPhase.PREPARING) dispatch(CallInput.Failed(message, now()))
            }
            val target = request.leadId?.takeIf { it.isNotBlank() }?.let { leadId ->
                try {
                    withTimeoutOrNull(TARGET_TIMEOUT_MS) {
                        withContext(Dispatchers.IO) {
                            DialerCallTargetParser.parse(
                                TelecallerCore.client(ctx).call(
                                    "leads", "getDialerCallTarget", DialerCallTargetParser.request(leadId),
                                ),
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TelecallerCoreException.SessionInvalid) {
                    failIfCurrent(e.message ?: "Please sign in again")
                    return@launch
                } catch (e: Exception) {
                    failIfCurrent(e.message ?: "Could not verify permission to call this lead")
                    return@launch
                }
            }
            val current = _state.value
            if (current.sessionId != session || current.phase != CallPhase.PREPARING) return@launch
            if (initiatingToken.isBlank() || SessionManager(ctx).token != initiatingToken) {
                dispatch(CallInput.Failed("Session changed. Please try again.", now()))
                return@launch
            }
            val destination = LeadCallRouting.destination(target, request.knownPhone, scoped = false)
            if (destination == null) {
                dispatch(CallInput.Failed("This lead has no callable phone number", now()))
                return@launch
            }
            if (!OutboundDialerAccess.permits(config, SessionManager(ctx).token)) {
                failIfCurrent(OutboundDialerAccess.DENIED)
                return@launch
            }
            purposeIntent = request.purpose?.let { purpose ->
                PurposeIntent(
                    purpose,
                    CallPurposeAttribution.toDialableDigits(destination),
                    SessionManager(ctx).token,
                )
            }
            dispatch(
                CallInput.OutgoingDial(
                    number = destination,
                    displayName = LeadCallRouting.displayName(target, request.displayName),
                    purpose = request.purpose,
                    source = CallSource.APP,
                    now = now(),
                ),
            )
            if (!ModernDialerWebViewBridge.call(destination, config, initiatingToken)) {
                dispatch(CallInput.Failed("Another dialer call is already active", now()))
            } else {
                ModernDialerWebViewBridge.requestState()
            }
        }
        return true
    }

    // ── In-call controls ─────────────────────────────────────────────────

    fun hangup(context: Context) {
        init(context)
        onMain {
            val current = _state.value
            when {
                !current.isLive -> {
                    if (ModernDialerWebViewBridge.hasActiveCall()) ModernDialerWebViewBridge.hangup()
                    runCatching { context.stopService(Intent(context, ModernDialerCallService::class.java)) }
                    ModernDialerCallController.clearActive(context)
                }
                current.phase == CallPhase.RINGING -> declineIncoming(context)
                current.phase == CallPhase.PREPARING -> dispatch(CallInput.HangupRequested(now()))
                else -> {
                    ModernDialerWebViewBridge.hangup()
                    current.serverCallId?.let { serverAction(context, it, current.eventId, "hangup") }
                    dispatch(CallInput.HangupRequested(now()))
                }
            }
        }
    }

    fun setMuted(muted: Boolean) = onMain {
        if (!_state.value.isLive) return@onMain
        ModernDialerWebViewBridge.setMuted(muted)
        dispatch(CallInput.MuteChanged(muted))
    }

    fun setHeld(held: Boolean) = onMain {
        if (_state.value.phase != CallPhase.ACTIVE) return@onMain
        ModernDialerWebViewBridge.setHold(held)
        dispatch(CallInput.HoldChanged(held))
    }

    fun setAudioRoute(context: Context, route: CallAudioRoute): Boolean {
        init(context)
        if (route == CallAudioRoute.BLUETOOTH && !CallAudio.hasBluetooth(context)) return false
        dispatch(CallInput.RouteChanged(route))
        if (!TelecomCallAdapter.applyRoute(route)) {
            runCatching {
                context.startService(
                    Intent(context, ModernDialerCallService::class.java).apply {
                        action = ModernDialerCallController.ACTION_SELECT_AUDIO_ROUTE
                        putExtra(ModernDialerCallController.EXTRA_CALL_ID, callServiceId(_state.value))
                        putExtra(ModernDialerCallController.EXTRA_AUDIO_ROUTE, route.name)
                    },
                )
            }.onFailure { Log.w(TAG, "audio route change not delivered", it) }
        }
        return true
    }

    // ── Telecom callbacks (main thread) ──────────────────────────────────

    internal fun onTelecomShowIncomingUi(sessionId: Long) {
        val current = _state.value
        val ctx = appContext ?: return
        if (current.sessionId == sessionId && current.phase == CallPhase.RINGING) postIncoming(ctx, current, ringing = true)
    }

    internal fun onTelecomSilence(sessionId: Long) {
        val current = _state.value
        val ctx = appContext ?: return
        if (current.sessionId == sessionId && current.phase == CallPhase.RINGING) postIncoming(ctx, current, ringing = false)
    }

    internal fun onTelecomAnswer(sessionId: Long) {
        val current = _state.value
        val ctx = appContext ?: return
        val data = incomingData ?: return
        if (current.sessionId != sessionId || current.phase != CallPhase.RINGING) return
        runCatching {
            ctx.startActivity(ModernDialerCallController.intentFor(ctx, data, ModernDialerCallController.ACTION_PICKUP))
        }.onFailure { Log.w(TAG, "could not open the answer screen", it) }
    }

    internal fun onTelecomReject(sessionId: Long) {
        val current = _state.value
        val ctx = appContext ?: return
        if (current.sessionId == sessionId && current.phase == CallPhase.RINGING) declineIncoming(ctx)
    }

    internal fun onTelecomDisconnect(sessionId: Long) {
        val current = _state.value
        val ctx = appContext ?: return
        if (current.sessionId == sessionId && current.isLive) hangup(ctx)
    }

    internal fun onTelecomHold(sessionId: Long, held: Boolean) {
        val current = _state.value
        if (current.sessionId != sessionId || current.phase != CallPhase.ACTIVE || current.held == held) return
        ModernDialerWebViewBridge.setHold(held)
        dispatch(CallInput.HoldChanged(held))
    }

    // ── Internals ────────────────────────────────────────────────────────

    private fun declineIncoming(context: Context) {
        val current = _state.value
        ModernDialerCallController.clearIncoming(context)
        current.serverCallId?.let { serverAction(context, it, current.eventId, "reject") }
        ModernDialerWebViewBridge.reject()
        dispatch(CallInput.Declined(now()))
    }

    private fun serverAction(context: Context, callId: String, eventId: String?, action: String) {
        val ctx = context.applicationContext
        scope.launch(Dispatchers.IO) {
            runCatching {
                val session = SessionManager(ctx)
                if (!session.isLoggedIn) return@runCatching
                MobileDialerApiCoordinator.performAction(
                    api = ApiService.create(),
                    token = session.bearerToken,
                    callId = callId,
                    action = action,
                    deviceId = MobileDialerApiCoordinator.deviceId(ctx),
                    eventId = eventId,
                )
            }.onFailure { Log.w(TAG, "dialer $action not accepted by the server", it) }
        }
    }

    private fun callServiceId(snapshot: CallSnapshot): String =
        snapshot.serverCallId ?: "mms-session-${snapshot.sessionId}"

    private fun startCallService(context: Context) {
        val snapshot = _state.value
        val intent = Intent(context, ModernDialerCallService::class.java).apply {
            action = ModernDialerCallController.ACTION_KEEP_ACTIVE
            putExtra(ModernDialerCallController.EXTRA_CALL_ID, callServiceId(snapshot))
            putExtra(ModernDialerCallController.EXTRA_DISPLAY_NAME, snapshot.title)
            putExtra(ModernDialerCallController.EXTRA_FROM_NUMBER, snapshot.number)
            putExtra(ModernDialerCallController.EXTRA_AUDIO_ROUTE, snapshot.route.name)
        }
        runCatching { context.startService(intent) }.onFailure {
            Log.w(TAG, "call service could not start; plain call notification only", it)
            appContext?.let { ctx -> CallNotifications.postOngoing(ctx, snapshot, callStyle = false) }
        }
    }

    private fun onBridgeEvent(event: DialerEvent) = onEvent(event, now())

    internal fun onEvent(event: DialerEvent, nowMs: Long) {
        val payload: Map<String, Any?> = event.payload
        when (event.type) {
            "agent:status" -> agentStatus = ((payload["agentStatus"] as? String) ?: (payload["status"] as? String))?.lowercase() ?: agentStatus
            "ready" -> agentStatus = ((payload["agentStatus"] as? String) ?: (payload["status"] as? String))?.lowercase() ?: agentStatus
            "transcript:update" -> {
                _transcript.value = transcriptBuffer.apply(payload)
                return
            }
            ModernDialerEventTypes.LOCAL_CALL_SENT -> purposeIntent?.let { intent ->
                val sent = CallPurposeAttribution.toDialableDigits(payload["destination"] as? String)
                if (sent.isNotEmpty() && sent == intent.destination && intent.sentAt == null) intent.sentAt = nowMs
            }
            "call:ringing-out" -> {
                if (!_state.value.isLive) {
                    val to = DialerEventReader.string(payload, DialerEventReader.OUTBOUND_FIELDS)
                    val matched = pendingExpected?.takeIf {
                        nowMs - pendingExpectedAt <= PENDING_TTL_MS &&
                            (to == null || digits(it.knownPhone).isEmpty() || digits(it.knownPhone) == digits(to))
                    }
                    pendingExpected = null
                    if (matched != null) {
                        dispatch(
                            CallInput.OutgoingDial(
                                number = to ?: matched.knownPhone.orEmpty(),
                                displayName = matched.displayName,
                                purpose = matched.purpose,
                                source = CallSource.APP,
                                now = nowMs,
                                leadId = matched.leadId,
                            ),
                        )
                        trackPurpose(event.type, payload, nowMs)
                        bindDialerCallId(event.type, payload)
                        return
                    }
                }
            }
        }
        trackPurpose(event.type, payload, nowMs)
        bindDialerCallId(event.type, payload)
        DialerEventReader.toInput(event.type, payload, nowMs)?.let(::dispatch)
    }

    private fun digits(value: String?): String = value?.filter { it.isDigit() }?.takeLast(10).orEmpty()

    private fun bindDialerCallId(type: String, payload: Map<String, Any?>) {
        if (CallPurposeAttribution.phaseOf(type, payload) != CallPurposeAttribution.Phase.STARTED) return
        val snapshot = _state.value
        if (snapshot.direction != CallDirection.OUTGOING || !snapshot.isLive) return
        val eventId = DialerEventReader.string(payload, DialerEventReader.CALL_ID_FIELDS)
            ?.takeIf { it !in setOf("placing", "ringing", "active") } ?: return
        val known = _dialerCallId.value?.takeIf { it.first == snapshot.sessionId }?.second
        val id = CallPurposeAttribution.correlate(
            snapshot.number,
            DialerEventReader.string(payload, DialerEventReader.OUTBOUND_FIELDS),
            eventId,
            known,
        ) ?: return
        if (id != known) _dialerCallId.value = snapshot.sessionId to id
    }

    private fun trackPurpose(type: String, payload: Map<String, Any?>, nowMs: Long) {
        val intent = purposeIntent ?: return
        if (type == "call:incoming" && intent.callId == null) {
            purposeIntent = null
            return
        }
        val phase = CallPurposeAttribution.phaseOf(type, payload) ?: return
        val callId = CallPurposeAttribution.bindCallId(
            intent,
            DialerEventReader.string(payload, DialerEventReader.CALL_ID_FIELDS),
            DialerEventReader.string(payload, DialerEventReader.OUTBOUND_FIELDS),
            nowMs,
        ) ?: return
        val alreadyDone = when (phase) {
            CallPurposeAttribution.Phase.STARTED -> intent.started
            CallPurposeAttribution.Phase.TERMINAL -> intent.terminal
        }
        if (alreadyDone || intent.settled) return
        intent.callId = callId
        when (phase) {
            CallPurposeAttribution.Phase.STARTED -> intent.started = true
            CallPurposeAttribution.Phase.TERMINAL -> intent.terminal = true
        }
        tagPurpose(intent, callId)
    }

    private fun tagPurpose(intent: PurposeIntent, callId: String) {
        val ctx = appContext ?: return
        scope.launch {
            val status = try {
                CallPurposeAttribution.record(
                    write = {
                        withContext(Dispatchers.IO) {
                            statusOf(
                                TelecallerCore.client(ctx).call(
                                    "calls",
                                    "tagPurpose",
                                    mapOf("dialerCallId" to callId, "purpose" to intent.purpose.wire),
                                ),
                            )
                        }
                    },
                    isCurrentSession = { SessionManager(ctx).token == intent.sessionToken },
                    sleep = { delay(it) },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e !is TelecallerCoreException.Core) {
                    Log.w(TAG, "Call purpose ${intent.purpose.wire} could not be recorded", e)
                }
                null
            }
            if (status != null) intent.settled = true
        }
    }

    private fun statusOf(element: JsonElement): String =
        element.takeIf { it.isJsonObject }?.asJsonObject?.get("status")
            ?.takeIf { it.isJsonPrimitive }?.asString ?: "unknown"

    /** Tests only: fresh state without touching Android Looper/Bridge. */
    internal fun resetForTest() {
        transitionObserver = null
        appContext = null
        listening = true
        _state.value = CallSnapshot()
        _dialerCallId.value = null
        _transcript.value = TranscriptState()
        pendingExpected = null
        pendingExpectedAt = 0
        pendingPlace = null
        pendingAnswerConfig = null
        purposeIntent = null
        incomingData = null
        incomingPostedSession = -1L
        missedPostedFor.clear()
        finishedCallIds.clear()
    }
}
