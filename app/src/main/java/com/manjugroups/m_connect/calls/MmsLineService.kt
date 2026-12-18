package com.manjugroups.m_connect.calls

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.manjugroups.m_connect.MainActivity
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.network.MobileDialerConfigResponse
import com.manjugroups.m_connect.notifications.DialerEvent
import com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the Mconnect softphone registered for the whole shift ([MmsLineKeeper]).
 * Isolated from GeoTrackService (uses channel `mms_line_on`, notification ID 47_301).
 */
class MmsLineService : Service() {
    companion object {
        private const val TAG = "MmsLineService"
        const val ACTION_STOP = "com.manjugroups.m_connect.calls.MMS_LINE_STOP"
        const val ACTION_TURN_OFF = "com.manjugroups.m_connect.calls.MMS_LINE_TURN_OFF"
        private const val CHANNEL = "mms_line_on"
        private const val NOTIFICATION_ID = 47_301
        private const val RECHECK_MS = 15 * 60_000L

        @Volatile var running = false
            private set
        @Volatile var pendingConfig: MobileDialerConfigResponse? = null
    }

    private var holding = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var recheck: Job? = null
    private var lineElsewhere = false

    private val bridgeListener: (DialerEvent) -> Unit = {
        val elsewhere = ModernDialerWebViewBridge.isLineInUseElsewhere()
        if (elsewhere != lineElsewhere) {
            lineElsewhere = elsewhere
            runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification()) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { shutDown(); return START_NOT_STICKY }
            ACTION_TURN_OFF -> { MmsLineKeeper.turnOffUntilNextClockIn(this); shutDown(); return START_NOT_STICKY }
        }
        if (!goForeground()) { shutDown(); return START_NOT_STICKY }
        running = true
        CallManager.init(applicationContext)
        if (!holding) {
            holding = true
            ModernDialerWebViewBridge.acquireScreen()
            ModernDialerWebViewBridge.addListener(bridgeListener)
        }
        pendingConfig?.let { config ->
            ModernDialerWebViewBridge.ensureLoaded(applicationContext, config) { result ->
                result.onFailure { Log.w(TAG, "line could not load", it) }
            }
            ModernDialerWebViewBridge.requestState()
        }
        if (recheck?.isActive != true) {
            recheck = scope.launch {
                while (isActive) {
                    delay(RECHECK_MS)
                    runCatching { MmsLineKeeper.refresh(applicationContext) }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground(): Boolean {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL else 0
        return runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
        }.onFailure { Log.w(TAG, "foreground refused", it) }.isSuccess
    }

    private fun buildNotification(): Notification {
        ensureChannel(this)
        val open = PendingIntent.getActivity(
            this, NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val turnOff = PendingIntent.getService(
            this, NOTIFICATION_ID + 1,
            Intent(this, MmsLineService::class.java).setAction(ACTION_TURN_OFF),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val micMissing = androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val text = if (lineElsewhere) {
            "Your line is in use on the web dialer, so calls ring there"
        } else if (micMissing) {
            "Allow the microphone for Mconnect to answer calls"
        } else {
            "You can receive calls until you clock out"
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Mconnect line on")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, "Turn off", turnOff)
            .build()
    }

    private fun shutDown() {
        running = false
        if (holding) {
            holding = false
            ModernDialerWebViewBridge.removeListener(bridgeListener)
            ModernDialerWebViewBridge.releaseScreen()
        }
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (holding) {
            holding = false
            ModernDialerWebViewBridge.removeListener(bridgeListener)
            ModernDialerWebViewBridge.releaseScreen()
        }
        running = false
        super.onDestroy()
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Mconnect line", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows that your Mconnect line can receive calls during your shift"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
    }
}
