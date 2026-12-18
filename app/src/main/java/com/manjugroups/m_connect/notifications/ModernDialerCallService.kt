package com.manjugroups.m_connect.notifications

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.calls.CallAudioRoute
import com.manjugroups.m_connect.calls.CallManager
import com.manjugroups.m_connect.calls.CallNotifications
import com.manjugroups.m_connect.calls.CallPhase
import com.manjugroups.m_connect.calls.CallSnapshot
import com.manjugroups.m_connect.calls.TelecomCallAdapter
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.ui.common.AppToast as Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ModernDialerCallService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var audioFocusRequest: AudioFocusRequest? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var selectedRoute = AudioRoute.PHONE

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        if (focusChange == AudioManager.AUDIOFOCUS_GAIN && CallManager.state.value.isLive) {
            mainHandler.post { startCallAudio() }
        }
    }

    private enum class AudioRoute { PHONE, SPEAKER, BLUETOOTH }

    private companion object {
        const val TAG = "ModernDialerCallSvc"
        const val WAKE_LOCK_TIMEOUT_MS = 2L * 60L * 60L * 1000L
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CallManager.init(applicationContext)
        CallManager.serviceRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        when (intent.action) {
            ModernDialerCallController.ACTION_END_CALL -> {
                CallManager.hangup(applicationContext)
                return START_NOT_STICKY
            }
            ModernDialerCallController.ACTION_SELECT_AUDIO_ROUTE -> {
                selectedRoute = runCatching {
                    AudioRoute.valueOf(intent.getStringExtra(ModernDialerCallController.EXTRA_AUDIO_ROUTE).orEmpty())
                }.getOrDefault(selectedRoute)
                if (CallManager.state.value.phase == CallPhase.ACTIVE) startCallAudio()
                return START_NOT_STICKY
            }
        }
        val callId = intent.getStringExtra(ModernDialerCallController.EXTRA_CALL_ID).orEmpty()
        val displayName = intent.getStringExtra(ModernDialerCallController.EXTRA_DISPLAY_NAME)
        val number = intent.getStringExtra(ModernDialerCallController.EXTRA_FROM_NUMBER)
        val eventId = intent.getStringExtra(ModernDialerCallController.EXTRA_EVENT_ID)
        intent.getStringExtra(ModernDialerCallController.EXTRA_AUDIO_ROUTE)?.let { raw ->
            selectedRoute = runCatching { AudioRoute.valueOf(raw) }.getOrDefault(selectedRoute)
        }
        if (callId.isBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        when (intent.action) {
            ModernDialerCallController.ACTION_KEEP_ACTIVE -> {
                ModernDialerCallController.clearIncoming(this)
                goForeground(callId, displayName, number)
                acquireCallLocks()
                // ColorOS/Android WebRTC: let Chromium open getUserMedia before
                // switching into MODE_IN_COMMUNICATION; activateCallAudio() sends
                // ACTION_SET_AUDIO_ROUTE as soon as the call answers.
                if (CallManager.state.value.phase == CallPhase.ACTIVE) {
                    startCallAudio()
                }
                ModernDialerWebViewBridge.keepMediaAwake()
            }
            ModernDialerCallController.ACTION_PICKUP -> {
                ModernDialerCallController.clearIncoming(this)
                ModernDialerCallController.showActiveCall(this, callId, displayName, number)
                acquireCallLocks()
                startCallAudio()
                ModernDialerWebViewBridge.keepMediaAwake()
                performCallAction(callId, "pickup", eventId, startId)
            }
            ModernDialerCallController.ACTION_REJECT -> {
                ModernDialerCallController.clearIncoming(this)
                performCallAction(callId, "reject", eventId, startId)
            }
            ModernDialerCallController.ACTION_HANGUP -> {
                ModernDialerCallController.clearIncoming(this)
                performCallAction(callId, "hangup", eventId, startId)
            }
            ModernDialerCallController.ACTION_SET_AUDIO_ROUTE -> {
                selectedRoute = runCatching {
                    AudioRoute.valueOf(
                        intent.getStringExtra(ModernDialerCallController.EXTRA_AUDIO_ROUTE).orEmpty(),
                    )
                }.getOrDefault(selectedRoute)
                startCallAudio()
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (CallManager.serviceInForeground) {
            runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        }
        CallManager.serviceInForeground = false
        CallManager.serviceRunning = false
        ModernDialerCallController.clearActive(applicationContext)
        stopCallAudio()
        releaseCallLocks()
        scope.cancel()
        super.onDestroy()
    }

    private fun goForeground(callId: String, displayName: String?, number: String?) {
        val live = CallManager.state.value
        val snapshot = if (live.isLive) live else CallSnapshot(
            phase = CallPhase.DIALING,
            displayName = displayName,
            number = number,
        )
        val phoneCall = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        } else {
            0
        }
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val microphone = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && micGranted) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        val attempts = listOf(phoneCall or microphone, phoneCall).distinct()
        for (types in attempts) {
            val started = runCatching {
                ServiceCompat.startForeground(
                    this,
                    ModernDialerCallController.ACTIVE_NOTIFICATION_ID,
                    CallNotifications.ongoing(this, snapshot, callStyle = true),
                    types,
                )
            }
            if (started.isSuccess) {
                CallManager.serviceInForeground = true
                return
            }
            Log.w(TAG, "foreground call service refused (types=$types)", started.exceptionOrNull())
        }
        CallManager.serviceInForeground = false
        Log.w(TAG, "Call foreground service could not start; continuing with plain notification")
        CallNotifications.postOngoing(this, snapshot, callStyle = false)
    }

    private fun acquireCallLocks() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null && (cpuWakeLock == null || cpuWakeLock?.isHeld != true)) {
                cpuWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "Mconnect:MmsCallCpu",
                ).apply {
                    setReferenceCounted(false)
                    acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            if (wm != null && (wifiLock == null || wifiLock?.isHeld != true)) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "Mconnect:MmsCallWifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseCallLocks() {
        runCatching {
            if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release()
            cpuWakeLock = null
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
            wifiLock = null
        }
    }

    private fun startCallAudio() {
        val telecomActive = TelecomCallAdapter.hasActiveConnection()
        if (telecomActive) {
            TelecomCallAdapter.applyRoute(
                runCatching { CallAudioRoute.valueOf(selectedRoute.name) }.getOrDefault(CallAudioRoute.PHONE),
            )
        }
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        runCatching {
            if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest == null) {
                audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setOnAudioFocusChangeListener(audioFocusChangeListener, mainHandler)
                    .build()
                audioManager.requestAudioFocus(audioFocusRequest!!)
            } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                )
            }
            applyAudioRoute(audioManager)
            mainHandler.postDelayed({
                if (CallManager.state.value.isLive) {
                    runCatching { applyAudioRoute(audioManager) }
                }
            }, 600L)
        }
    }

    @Suppress("DEPRECATION")
    private fun applyAudioRoute(audioManager: AudioManager): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val wantedTypes = when (selectedRoute) {
                AudioRoute.PHONE -> listOf(
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                )
                AudioRoute.SPEAKER -> listOf(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                AudioRoute.BLUETOOTH -> listOf(
                    android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER,
                )
            }
            val devices = audioManager.availableCommunicationDevices
            val device = wantedTypes.firstNotNullOfOrNull { type ->
                devices.firstOrNull { it.type == type }
            } ?: return false
            val applied = audioManager.setCommunicationDevice(device)
            if (selectedRoute == AudioRoute.PHONE) {
                audioManager.isSpeakerphoneOn = false
            }
            return applied
        }
        return when (selectedRoute) {
            AudioRoute.PHONE -> {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = false
                true
            }
            AudioRoute.SPEAKER -> {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = true
                true
            }
            AudioRoute.BLUETOOTH -> {
                if (!audioManager.isBluetoothScoAvailableOffCall) return false
                audioManager.isSpeakerphoneOn = false
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                true
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun stopCallAudio() {
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let(audioManager::abandonAudioFocusRequest)
            } else {
                audioManager.abandonAudioFocus(audioFocusChangeListener)
            }
            audioFocusRequest = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun performCallAction(callId: String, action: String, eventId: String?, startId: Int) {
        scope.launch {
            var succeeded = false
            try {
                val session = SessionManager(applicationContext)
                if (!session.isLoggedIn) throw IllegalStateException("Login required")
                val api = ApiService.create()
                val deviceId = MobileDialerApiCoordinator.deviceId(applicationContext)
                val response = MobileDialerApiCoordinator.performAction(
                    api = api,
                    token = session.bearerToken,
                    callId = callId,
                    action = action,
                    deviceId = deviceId,
                    eventId = eventId,
                )
                if (!response.success) {
                    throw IllegalStateException(response.error ?: "Dialer action was not accepted")
                }
                when (action) {
                    "pickup" -> {
                        val config = api.getMobileDialerConfig(session.bearerToken)
                        config.mapping?.token?.takeIf { it.isNotBlank() }
                            ?: throw IllegalStateException("Modern Dialer token missing")
                        ModernDialerWebViewBridge.ensureLoaded(applicationContext, config)
                        ModernDialerWebViewBridge.pickup()
                    }
                    "reject" -> ModernDialerWebViewBridge.reject()
                    "hangup" -> ModernDialerWebViewBridge.hangup()
                    else -> throw IllegalStateException("Unsupported dialer action: $action")
                }
                succeeded = true
                if (action != "pickup") {
                    ModernDialerCallController.clearActive(applicationContext)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(
                        applicationContext,
                        "Dialer ${action} failed: ${e.message ?: "unknown"}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                if (action != "pickup") {
                    ModernDialerCallController.clearActive(applicationContext)
                }
            } finally {
                if (action != "pickup" || !succeeded) {
                    ModernDialerCallController.clearActive(applicationContext)
                    stopSelf(startId)
                }
            }
        }
    }
}
