package com.manjugroups.m_connect.audio

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.CpMeetingAudioRequest
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.SiteVisitSessionAudioRequest
import com.manjugroups.m_connect.network.StorageUploader
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Uploads a finished meeting recording and saves it against the SV (session
 * audio) or the CP trip (meeting audio). Runs when the network is available
 * and retries with back-off, so the recording is never lost. The file is
 * deleted only after the server saved it.
 */
class MeetingAudioUploadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val kind = inputData.getString(KEY_KIND) ?: return Result.failure()
        val targetId = inputData.getString(KEY_TARGET_ID) ?: return Result.failure()
        val path = inputData.getString(KEY_PATH) ?: return Result.failure()
        val durationMs = inputData.getLong(KEY_DURATION_MS, 0L).takeIf { it > 0 }
        val photoId = inputData.getString(KEY_PHOTO_ID)
        val file = File(path)
        if (!file.exists()) return Result.success()

        val session = SessionManager(applicationContext)
        // Logged out: try again later, but stop after MAX_ATTEMPTS.
        if (!session.isLoggedIn) return giveUpOrRetry()
        val token = session.bearerToken

        val storageId = uploadMeetingAudioFile(token, file) ?: return giveUpOrRetry()
        val saved = runCatching {
            saveMeetingAudio(token, kind, targetId, storageId, durationMs, photoId)
        }.getOrDefault(false)
        if (!saved) return giveUpOrRetry()
        runCatching { file.delete() }
        return Result.success()
    }

    // The file is kept on the phone when we give up.
    private fun giveUpOrRetry(): Result =
        if (runAttemptCount >= MAX_ATTEMPTS) Result.failure() else Result.retry()

    companion object {
        private const val KEY_KIND = "kind"
        private const val KEY_TARGET_ID = "targetId"
        private const val KEY_PATH = "path"
        private const val KEY_DURATION_MS = "durationMs"
        private const val KEY_PHOTO_ID = "arrivalPhotoStorageId"
        private const val MAX_ATTEMPTS = 20

        const val KIND_SV = "sv"
        const val KIND_CP = "cp"

        fun enqueue(
            context: Context,
            kind: String,
            targetId: String,
            recording: MeetingAudioRecorder.Recording,
            arrivalPhotoStorageId: String? = null,
        ) {
            val request = OneTimeWorkRequestBuilder<MeetingAudioUploadWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(
                    workDataOf(
                        KEY_KIND to kind,
                        KEY_TARGET_ID to targetId,
                        KEY_PATH to recording.file.absolutePath,
                        KEY_DURATION_MS to recording.durationMs,
                        KEY_PHOTO_ID to arrivalPhotoStorageId,
                    ),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "meeting-audio-$kind-$targetId",
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        /** Upload for a recording identified only by its key ("sv:<id>" / "cp:<id>"). */
        fun enqueueForKey(context: Context, recording: MeetingAudioRecorder.Recording) {
            val kind = recording.key.substringBefore(':')
            val id = recording.key.substringAfter(':', "")
            if ((kind != KIND_SV && kind != KIND_CP) || id.isBlank()) return
            enqueue(context, kind, id, recording)
        }

        /** Uploads the file; returns the storage id or null. */
        suspend fun uploadMeetingAudioFile(token: String, file: File): String? =
            StorageUploader.upload(
                api = ApiService.create(),
                token = token,
                file = file,
                attempts = 2,
                contentType = "audio/aac",
                compressImages = false,
            ).storageId

        /** Saves an uploaded recording on the SV or the CP trip. */
        suspend fun saveMeetingAudio(
            token: String,
            kind: String,
            targetId: String,
            storageId: String,
            durationMs: Long?,
            arrivalPhotoStorageId: String?,
        ): Boolean {
            val api = GeoTrackApi.create()
            val response = if (kind == KIND_SV) {
                api.saveSiteVisitSessionAudio(
                    token,
                    SiteVisitSessionAudioRequest(id = targetId, storageId = storageId, durationMs = durationMs),
                )
            } else {
                api.saveCpMeetingAudio(
                    token,
                    CpMeetingAudioRequest(
                        visitId = targetId,
                        storageId = storageId,
                        durationMs = durationMs,
                        arrivalPhotoStorageId = arrivalPhotoStorageId,
                    ),
                )
            }
            return response.success
        }
    }
}
