package com.manjugroups.m_connect.ui.home

import android.Manifest
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.manjugroups.m_connect.audio.MeetingAudioRecorder
import com.manjugroups.m_connect.audio.MeetingAudioUploadWorker
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.ui.common.toastSafe
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * SV & CP update flow (MMS-278): after "Did you see the client? → Yes" the
 * field staff turns ON the meeting recording, meets the client, then ends the
 * session. The recording is uploaded and saved on the CP trip, then the
 * arrival photo and the client's OTP follow. Recording keeps going when the
 * screen is locked.
 */
class MeetingAudioBottomSheet : BottomSheetDialogFragment() {

    private val handler = Handler(Looper.getMainLooper())
    private var tvStatus: TextView? = null
    private var tvTimer: TextView? = null
    private var btnPrimary: MaterialButton? = null
    private var btnSecondary: MaterialButton? = null
    private var pendingRecording: MeetingAudioRecorder.Recording? = null

    private val visitId: String get() = requireArguments().getString(ARG_VISIT_ID).orEmpty()
    private val photoId: String? get() = requireArguments().getString(ARG_PHOTO_ID)
    private val key: String get() = MeetingAudioRecorder.cpKey(visitId)

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startRecording()
        } else {
            showMessage("Allow the microphone in Settings to record the meeting.", error = true)
            offerWayOut(primaryLabel = "Open settings") { openAppSettings() }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!MeetingAudioRecorder.isRecording(key)) return
            val seconds = MeetingAudioRecorder.elapsedMs() / 1000
            tvTimer?.text = String.format(Locale.US, "%02d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60)
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        isCancelable = false
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        root.addView(TextView(ctx).apply {
            text = "Record the meeting"
            setTextColor(Color.parseColor("#1D2939"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
        })
        tvStatus = TextView(ctx).apply {
            text = "Turn on the recording before you talk to the client. The whole meeting is recorded, " +
                "even with the screen locked. End the session when the meeting is over."
            setTextColor(Color.parseColor("#667085"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(tvStatus)
        tvTimer = TextView(ctx).apply {
            text = "00:00:00"
            setTextColor(Color.parseColor("#B42318"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            setTypeface(typeface, Typeface.BOLD)
            visibility = View.GONE
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(tvTimer)
        btnPrimary = MaterialButton(ctx).apply { isAllCaps = false }
        root.addView(btnPrimary, fullWidth(dp(12)))
        btnSecondary = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            isAllCaps = false
            visibility = View.GONE
        }
        root.addView(btnSecondary, fullWidth(dp(8)))
        renderIdleOrRecording()
        return root
    }

    override fun onDestroyView() {
        handler.removeCallbacks(ticker)
        super.onDestroyView()
    }

    private fun renderIdleOrRecording() {
        if (MeetingAudioRecorder.isRecording(key)) {
            tvTimer?.visibility = View.VISIBLE
            showMessage("Recording… End the session when the meeting is over.")
            btnPrimary?.text = "End session"
            btnPrimary?.isEnabled = true
            btnPrimary?.setOnClickListener { endSession() }
            btnSecondary?.visibility = View.GONE
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        } else {
            tvTimer?.visibility = View.GONE
            btnPrimary?.text = "Start recording"
            btnPrimary?.isEnabled = true
            btnPrimary?.setOnClickListener { onStartClicked() }
            btnSecondary?.visibility = View.GONE
        }
    }

    private fun onStartClicked() {
        val ctx = context ?: return
        if (MeetingAudioRecorder.hasMicPermission(ctx)) startRecording()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startRecording() {
        val app = context?.applicationContext ?: return
        if (!MeetingAudioRecorder.start(app, key, "Recording the CP meeting")) {
            showMessage("Could not start the recording (is a call on?). Try again.", error = true)
            offerWayOut(primaryLabel = "Try again") { onStartClicked() }
            return
        }
        renderIdleOrRecording()
    }

    /** Never leave the field staff stuck: retry, or continue without the audio. */
    private fun offerWayOut(primaryLabel: String, onPrimary: () -> Unit) {
        btnPrimary?.isEnabled = true
        btnPrimary?.text = primaryLabel
        btnPrimary?.setOnClickListener { onPrimary() }
        btnSecondary?.visibility = View.VISIBLE
        btnSecondary?.text = "Continue without recording"
        btnSecondary?.setOnClickListener { finish(uploaded = false) }
    }

    private fun openAppSettings() {
        val ctx = context ?: return
        runCatching {
            startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", ctx.packageName, null),
                ),
            )
        }
        // Back from Settings: try again with the current permission.
        btnPrimary?.text = "Start recording"
        btnPrimary?.setOnClickListener { onStartClicked() }
    }

    private fun endSession() {
        val app = context?.applicationContext ?: return
        handler.removeCallbacks(ticker)
        val recording = MeetingAudioRecorder.stop(app, key)
        if (recording == null) {
            showMessage("The recording could not be saved. Record again.", error = true)
            renderIdleOrRecording()
            offerWayOut(primaryLabel = "Start recording") { onStartClicked() }
            return
        }
        pendingRecording = recording
        upload(recording)
    }

    private fun upload(recording: MeetingAudioRecorder.Recording) {
        btnPrimary?.isEnabled = false
        btnPrimary?.text = "Saving recording…"
        btnSecondary?.visibility = View.GONE
        showMessage("Uploading the meeting recording…")
        viewLifecycleOwner.lifecycleScope.launch {
            val token = SessionManager(requireContext()).bearerToken
            val saved = runCatching {
                val storageId = MeetingAudioUploadWorker.uploadMeetingAudioFile(token, recording.file)
                storageId != null && MeetingAudioUploadWorker.saveMeetingAudio(
                    token = token,
                    kind = MeetingAudioUploadWorker.KIND_CP,
                    targetId = visitId,
                    storageId = storageId,
                    durationMs = recording.durationMs,
                    arrivalPhotoStorageId = photoId,
                )
            }.getOrDefault(false)
            if (!isAdded) return@launch
            if (saved) {
                runCatching { recording.file.delete() }
                finish(uploaded = true)
                return@launch
            }
            showMessage("The recording didn't upload. It is saved on this phone.", error = true)
            btnPrimary?.isEnabled = true
            btnPrimary?.text = "Retry upload"
            btnPrimary?.setOnClickListener { upload(recording) }
            btnSecondary?.visibility = View.VISIBLE
            btnSecondary?.text = "Upload later and continue"
            btnSecondary?.setOnClickListener {
                MeetingAudioUploadWorker.enqueue(
                    requireContext().applicationContext,
                    MeetingAudioUploadWorker.KIND_CP,
                    visitId,
                    recording,
                    photoId,
                )
                toastSafe("The recording will upload when the signal is back.")
                finish(uploaded = false)
            }
        }
    }

    private fun finish(uploaded: Boolean) {
        setFragmentResult(RESULT_KEY, bundleOf(KEY_UPLOADED to uploaded))
        dismissAllowingStateLoss()
    }

    private fun showMessage(text: String, error: Boolean = false) {
        tvStatus?.text = text
        tvStatus?.setTextColor(Color.parseColor(if (error) "#B42318" else "#667085"))
    }

    private fun fullWidth(top: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = top }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        const val RESULT_KEY = "cp_meeting_audio_done"
        const val KEY_UPLOADED = "uploaded"
        private const val ARG_VISIT_ID = "visitId"
        private const val ARG_PHOTO_ID = "arrivalPhotoStorageId"

        /** CP types whose meeting is recorded (server: lib/cpMeetingAudio.ts). */
        private val AUDIO_CP_TYPES = setOf("new_client_cp", "follow_up", "sv_cum_cp")

        fun cpTypeNeedsMeetingAudio(cpType: String?): Boolean {
            val type = cpType?.trim()?.lowercase(Locale.US) ?: return false
            return type in AUDIO_CP_TYPES
        }

        fun newInstance(visitId: String, arrivalPhotoStorageId: String?) = MeetingAudioBottomSheet().apply {
            arguments = bundleOf(ARG_VISIT_ID to visitId, ARG_PHOTO_ID to arrivalPhotoStorageId)
        }
    }
}
