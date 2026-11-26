package com.manjugroups.m_connect.audio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.manjugroups.m_connect.R
import java.io.File

/**
 * SV & CP update flow (MMS-278): records the SV counselling session (Site
 * Incharge, QR scan → outcome) and the CP meeting (field staff, arrival photo
 * → OTP). One recording at a time. A microphone foreground service keeps the
 * recording running while the screen is locked or the app is in the
 * background; the recorder itself lives in this object (same process).
 *
 * Files are kept in the app's private storage until [MeetingAudioUploadWorker]
 * uploads them, so a closed app or a weak signal never loses a recording.
 *
 * With a [LiveTranscriptStreamer] (SV counselling, live text on) the mic goes
 * through [PcmAacRecorder] so the same audio also streams live; if that can't
 * start, the normal MediaRecorder recording runs without live text.
 */
object MeetingAudioRecorder {

    private const val TAG = "MeetingAudioRecorder"
    private const val PREFS = "meeting_audio_recorder"
    private const val PREF_KEY = "active_key"
    private const val PREF_PATH = "active_path"
    private const val PREF_STARTED_AT = "active_started_at"

    data class Recording(val key: String, val file: File, val durationMs: Long)

    /** Longest single recording; the recorder stops itself after this. */
    private const val MAX_DURATION_MS = 4 * 60 * 60 * 1000

    private var recorder: MediaRecorder? = null
    private var pcmRecorder: PcmAacRecorder? = null
    private var live: LiveTranscriptStreamer? = null
    private var activeKey: String? = null
    private var activeFile: File? = null
    private var startedAt: Long = 0L
    @Volatile private var maxDurationReached = false

    /** "sv:<siteVisitId>" or "cp:<visitId>". */
    fun svKey(siteVisitId: String) = "sv:$siteVisitId"
    fun cpKey(visitId: String) = "cp:$visitId"

    fun hasMicPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun running(): Boolean = recorder != null || pcmRecorder != null

    @Synchronized
    fun isRecording(key: String? = null): Boolean =
        running() && (key == null || key == activeKey)

    @Synchronized
    fun activeKey(): String? = if (running()) activeKey else null

    @Synchronized
    fun elapsedMs(): Long = if (running()) System.currentTimeMillis() - startedAt else 0L

    /**
     * Starts recording for [key]. Returns false (and records nothing) when the
     * microphone permission is missing or the recorder cannot start. A
     * recording already running for the same key is kept. [liveStream], when
     * given, also receives the audio for the live transcript; it is closed
     * when the recording stops (or right away if it can't be used).
     */
    @Synchronized
    fun start(
        context: Context,
        key: String,
        title: String,
        liveStream: LiveTranscriptStreamer? = null,
    ): Boolean {
        if (running() && activeKey == key) {
            liveStream?.end()
            return true
        }
        if (!hasMicPermission(context)) {
            liveStream?.end()
            return false
        }
        if (running()) {
            // A different visit is still recording: close it and upload it in
            // the background, so that recording is never lost.
            stopInternal(context)?.let { MeetingAudioUploadWorker.enqueueForKey(context, it) }
        }
        val dir = File(context.filesDir, "meeting_audio").apply { mkdirs() }
        val safeKey = key.replace(Regex("[^A-Za-z0-9_-]"), "_")
        // AAC in ADTS frames: still playable if the app is killed mid-recording
        // (an MP4 file without its index is not).
        val file = File(dir, "${safeKey}_${System.currentTimeMillis()}.aac")
        maxDurationReached = false
        if (liveStream != null) {
            val pcm = PcmAacRecorder(file, MAX_DURATION_MS.toLong(), liveStream::onPcm)
            if (pcm.start()) {
                pcmRecorder = pcm
                live = liveStream
                return begin(context, key, file, title)
            }
            // Mic or encoder refused: record as before, without live text.
            liveStream.end()
            runCatching { file.delete() }
        }
        val created = runCatching {
            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            mr.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                // Speech: mono 32 kbps keeps an hour near 15 MB.
                setAudioChannels(1)
                setAudioSamplingRate(22_050)
                setAudioEncodingBitRate(32_000)
                setMaxDuration(MAX_DURATION_MS)
                setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                        maxDurationReached = true
                    }
                }
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
        }.onFailure { Log.w(TAG, "could not start recording", it) }.getOrNull() ?: run {
            runCatching { file.delete() }
            return false
        }
        recorder = created
        return begin(context, key, file, title)
    }

    /** Common bookkeeping once a recorder runs: prefs + foreground service. */
    private fun begin(context: Context, key: String, file: File, title: String): Boolean {
        activeKey = key
        activeFile = file
        startedAt = System.currentTimeMillis()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREF_KEY, key)
            .putString(PREF_PATH, file.absolutePath)
            .putLong(PREF_STARTED_AT, startedAt)
            .apply()
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MeetingAudioRecorderService::class.java)
                    .putExtra(MeetingAudioRecorderService.EXTRA_TITLE, title),
            )
        }.onFailure { Log.w(TAG, "could not start the recording service", it) }
        return true
    }

    /**
     * The app was killed while recording: upload what was saved (ADTS stays
     * playable). Call on app start; does nothing while a recording runs.
     */
    @Synchronized
    fun recoverInterrupted(context: Context) {
        if (running()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = prefs.getString(PREF_KEY, null)
        val path = prefs.getString(PREF_PATH, null)
        val started = prefs.getLong(PREF_STARTED_AT, 0L)
        prefs.edit().clear().apply()
        if (key.isNullOrBlank() || path.isNullOrBlank()) return
        val file = File(path)
        if (!file.exists() || file.length() == 0L) return
        val duration = (file.lastModified() - started).takeIf { started > 0 && it > 0 } ?: 0L
        MeetingAudioUploadWorker.enqueueForKey(context, Recording(key, file, duration))
    }

    /** Stops the recording for [key] (any key when null) and returns its file. */
    @Synchronized
    fun stop(context: Context, key: String? = null): Recording? {
        if (!running()) return null
        if (key != null && key != activeKey) return null
        return stopInternal(context)
    }

    private fun stopInternal(context: Context): Recording? {
        val mr = recorder
        val pcm = pcmRecorder
        if (mr == null && pcm == null) return null
        val key = activeKey
        val file = activeFile
        val duration = System.currentTimeMillis() - startedAt
        // After the max duration the recorder has already stopped itself.
        val stopped = if (pcm != null) {
            pcm.stop()
        } else {
            runCatching { mr?.stop() }.isSuccess || maxDurationReached
        }
        runCatching { mr?.release() }
        recorder = null
        pcmRecorder = null
        live?.end()
        live = null
        activeKey = null
        activeFile = null
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        // Stopping a foreground service before it called startForeground
        // crashes the app; if it has not started yet it stops itself.
        if (MeetingAudioRecorderService.foregroundStarted) {
            runCatching {
                context.stopService(Intent(context, MeetingAudioRecorderService::class.java))
            }
        }
        if (!stopped || key == null || file == null || !file.exists() || file.length() == 0L) {
            runCatching { file?.delete() }
            return null
        }
        return Recording(key, file, duration)
    }
}

/** Keeps the microphone available while a meeting is being recorded. */
class MeetingAudioRecorderService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Recording the meeting"
        val notification = buildNotification(title)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.isSuccess
        if (started) foregroundStarted = true
        // Not started, or the recording already ended before we got here.
        if (!started || !MeetingAudioRecorder.isRecording()) stopSelf()
        // Not restarted by the system: the recorder lives with the process.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        foregroundStarted = false
        super.onDestroy()
    }

    private fun buildNotification(title: String): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(CHANNEL_ID) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Meeting recording", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending = launch?.let {
            android.app.PendingIntent.getActivity(
                this,
                0,
                it,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_chat_mic)
            .setContentTitle(title)
            .setContentText("Recording is on. Tap Stop Recording in the app when you finish.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .build()
    }

    companion object {
        /** True once startForeground ran, so stopService is safe. */
        @Volatile
        var foregroundStarted = false
        const val EXTRA_TITLE = "title"
        private const val CHANNEL_ID = "meeting_audio"
        private const val NOTIFICATION_ID = 7_278
    }
}
