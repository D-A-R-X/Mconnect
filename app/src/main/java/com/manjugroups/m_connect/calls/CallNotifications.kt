package com.manjugroups.m_connect.calls

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import com.manjugroups.m_connect.MainActivity
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.notifications.ModernDialerCallController
import com.manjugroups.m_connect.notifications.ModernDialerCallService

/**
 * Call notification channels and the ongoing / missed / bridge-incoming call
 * notifications. Isolated from GeoTrackService (which uses `geotrack_channel` / 9001).
 */
object CallNotifications {
    const val CHANNEL_RINGING = "mconnect_calls_ringing"
    const val CHANNEL_ONGOING = "mconnect_calls_ongoing"
    const val CHANNEL_MISSED = "mconnect_calls_missed"

    const val MISSED_NOTIFICATION_ID = 730_103
    const val BRIDGE_INCOMING_NOTIFICATION_ID = 730_104

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_RINGING) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_RINGING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Rings for incoming Mconnect line calls"
                    setSound(
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 1_000, 1_000)
                    enableLights(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
            )
        }
        if (manager.getNotificationChannel(CHANNEL_ONGOING) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ONGOING, "Ongoing calls", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows the Mconnect call in progress"
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                },
            )
        }
        if (manager.getNotificationChannel(CHANNEL_MISSED) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_MISSED, "Missed calls", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Mconnect line calls you didn't answer"
                },
            )
        }
    }

    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun requestCode(sessionId: Long, salt: Int): Int = ("mms-call:$sessionId:$salt").hashCode()

    fun ongoing(context: Context, snapshot: CallSnapshot, callStyle: Boolean): Notification {
        ensureChannels(context)
        val open = PendingIntent.getActivity(
            context,
            requestCode(snapshot.sessionId, 1),
            InCallActivity.intent(context, InCallActivity.ACTION_SHOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hangup = PendingIntent.getService(
            context,
            requestCode(snapshot.sessionId, 2),
            Intent(context, ModernDialerCallService::class.java).apply {
                action = ModernDialerCallController.ACTION_END_CALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val status = statusText(snapshot)
        val builder = NotificationCompat.Builder(context, CHANNEL_ONGOING)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(snapshot.title)
            .setContentText(listOfNotNull(status, snapshot.number?.takeIf { it != snapshot.title }).joinToString(" · "))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        snapshot.answeredAt?.let {
            builder.setWhen(it).setShowWhen(true).setUsesChronometer(true)
        }
        if (callStyle) {
            builder.setStyle(
                NotificationCompat.CallStyle.forOngoingCall(
                    Person.Builder().setName(snapshot.title).setImportant(true).build(),
                    hangup,
                ),
            )
        } else {
            builder.addAction(0, "Hang up", hangup)
        }
        return builder.build()
    }

    fun statusText(snapshot: CallSnapshot): String = when (snapshot.phase) {
        CallPhase.PREPARING -> "Preparing call"
        CallPhase.DIALING -> "Calling"
        CallPhase.ANSWERING -> "Connecting"
        CallPhase.RINGING -> "Incoming call"
        CallPhase.ACTIVE -> if (snapshot.held) "On hold" else "Ongoing call"
        CallPhase.ENDED -> when (snapshot.endReason) {
            EndReason.MISSED -> "Missed call"
            EndReason.DECLINED -> "Declined"
            EndReason.NO_ANSWER -> "No answer"
            EndReason.FAILED -> "Call failed"
            EndReason.ANSWERED_ELSEWHERE -> "Answered on another device"
            else -> "Call ended"
        }
        CallPhase.IDLE -> "Mconnect line"
    }

    @SuppressLint("MissingPermission")
    fun postOngoing(context: Context, snapshot: CallSnapshot, callStyle: Boolean) {
        if (!canPost(context)) return
        runCatching {
            NotificationManagerCompat.from(context).notify(
                ModernDialerCallController.ACTIVE_NOTIFICATION_ID,
                ongoing(context, snapshot, callStyle),
            )
        }.onFailure {
            if (callStyle) postOngoing(context, snapshot, callStyle = false)
        }
    }

    @SuppressLint("MissingPermission")
    fun postBridgeIncoming(context: Context, snapshot: CallSnapshot) {
        if (!canPost(context)) return
        ensureChannels(context)
        fun screen(action: String, salt: Int) = PendingIntent.getActivity(
            context,
            requestCode(snapshot.sessionId, salt),
            InCallActivity.intent(context, action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val show = screen(InCallActivity.ACTION_SHOW, 11)
        val answer = screen(InCallActivity.ACTION_ANSWER, 12)
        val decline = screen(InCallActivity.ACTION_DECLINE, 13)
        val caller = snapshot.displayName?.takeIf { it.isNotBlank() } ?: snapshot.number ?: "Incoming call"
        val notification = NotificationCompat.Builder(context, CHANNEL_RINGING)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(caller)
            .setContentText("Incoming call · Mconnect line")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(show)
            .setFullScreenIntent(show, true)
            .setStyle(
                NotificationCompat.CallStyle.forIncomingCall(
                    Person.Builder().setName(caller).setImportant(true).build(),
                    decline,
                    answer,
                ),
            )
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(BRIDGE_INCOMING_NOTIFICATION_ID, notification) }
    }

    fun cancelBridgeIncoming(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(BRIDGE_INCOMING_NOTIFICATION_ID) }
    }

    @SuppressLint("MissingPermission")
    fun postMissed(context: Context, title: String, number: String?) {
        if (!canPost(context)) return
        ensureChannels(context)
        val open = PendingIntent.getActivity(
            context,
            MISSED_NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_MISSED)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Missed call")
            .setContentText(listOfNotNull(title, number?.takeIf { it != title }).joinToString(" · "))
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setContentIntent(open)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(MISSED_NOTIFICATION_ID, notification) }
    }

    fun ringTimeoutIntent(context: Context, callId: String, title: String?, number: String?): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            ("ring-timeout:$callId").hashCode(),
            Intent(context, CallNotificationReceiver::class.java).apply {
                action = CallNotificationReceiver.ACTION_RING_TIMEOUT
                putExtra(ModernDialerCallController.EXTRA_CALL_ID, callId)
                putExtra(ModernDialerCallController.EXTRA_DISPLAY_NAME, title)
                putExtra(ModernDialerCallController.EXTRA_FROM_NUMBER, number)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}

class CallNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RING_TIMEOUT) return
        CallManager.onRingNotificationTimedOut(
            context,
            callId = intent.getStringExtra(ModernDialerCallController.EXTRA_CALL_ID),
            title = intent.getStringExtra(ModernDialerCallController.EXTRA_DISPLAY_NAME),
            number = intent.getStringExtra(ModernDialerCallController.EXTRA_FROM_NUMBER),
        )
    }

    companion object {
        const val ACTION_RING_TIMEOUT = "com.manjugroups.m_connect.calls.RING_TIMEOUT"
    }
}
