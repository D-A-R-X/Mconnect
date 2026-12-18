package com.manjugroups.m_connect.ui.telecaller.review

import android.animation.ObjectAnimator
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.databinding.FragmentCallDetailBinding
import com.manjugroups.m_connect.telecaller.mywork.CallTalkTime
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import com.manjugroups.m_connect.telecaller.review.CallDetail
import com.manjugroups.m_connect.telecaller.review.CallDetailParser
import com.manjugroups.m_connect.telecaller.review.CoreReviewSource
import com.manjugroups.m_connect.telecaller.review.QuestionCoverage
import com.manjugroups.m_connect.telecaller.review.RecordingPlaybackCache
import com.manjugroups.m_connect.telecaller.review.TranscriptData
import com.manjugroups.m_connect.telecaller.review.TranscriptSpeakers
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import com.manjugroups.m_connect.ui.common.dismissRefresh
import com.manjugroups.m_connect.ui.common.setupPullToRefresh
import com.manjugroups.m_connect.ui.common.toastSafe
import com.manjugroups.m_connect.ui.telecaller.mywork.DialerChrome
import com.manjugroups.m_connect.ui.telecaller.mywork.WorkChips
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class CallDetailFragment : Fragment() {

    private var _binding: FragmentCallDetailBinding? = null
    private val binding get() = _binding!!

    private val callId: String by lazy { requireArguments().getString(ARG_CALL_ID).orEmpty() }
    private val leadId: String? by lazy { arguments?.getString(ARG_LEAD_ID) }
    private val source by lazy { CoreReviewSource(requireContext().applicationContext) }
    private val viewModel: CallDetailViewModel by viewModels { CallDetailViewModel.factory(source, callId, leadId) }

    private var skeleton: ObjectAnimator? = null
    private var player: ExoPlayer? = null
    private var progressJob: Job? = null
    private var playbackLoadJob: Job? = null
    private var retriedLink = false
    private var speedIndex = 0
    private var userSeeking = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentCallDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.swipeCallDetail.setupPullToRefresh { viewModel.load(userInitiated = true) }
        binding.btnCallDetailPlay.setOnClickListener { togglePlay() }
        binding.btnCallDetailSpeed.setOnClickListener { cycleSpeed() }
        binding.btnCallDetailSwap.setOnClickListener { viewModel.swapSpeakers() }
        binding.btnCallDetailRerun.setOnClickListener { viewModel.rerun() }
        binding.seekCallDetail.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) renderTime(p.toLong(), player?.duration ?: 0)
            }
            override fun onStartTrackingTouch(s: SeekBar?) { userSeeking = true }
            override fun onStopTrackingTouch(s: SeekBar?) {
                userSeeking = false
                player?.seekTo((s?.progress ?: 0).toLong())
            }
        })
        viewModel.load()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.messages.collect { toastSafe(it) } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        DialerChrome.apply(this)
    }

    override fun onPause() {
        playbackLoadJob?.cancel()
        _binding?.btnCallDetailPlay?.isEnabled = true
        player?.pause()
        DialerChrome.restore(this)
        super.onPause()
    }

    override fun onDestroyView() {
        progressJob?.cancel()
        val localUrl = player?.currentMediaItem?.localConfiguration?.uri?.toString()
        player?.release()
        context?.let { RecordingPlaybackCache.release(it, localUrl) }
        player = null
        skeleton?.cancel()
        skeleton = null
        _binding = null
        super.onDestroyView()
    }

    private fun render(state: CallDetailUiState) {
        val b = _binding ?: return
        if (!state.refreshing) b.swipeCallDetail.dismissRefresh()
        if (state.loading && state.detail == null) {
            b.callDetailSkeleton.visibility = View.VISIBLE
            if (skeleton == null) skeleton = SkeletonLoader.show(b.callDetailSkeleton, count = 2)
        } else {
            skeleton?.cancel(); skeleton = null
            b.callDetailSkeleton.visibility = View.GONE
            b.callDetailSkeleton.alpha = 1f
        }
        val error = if (state.notFound) "This call isn't available to you." else state.error
        b.tvCallDetailError.visibility = if (error != null) View.VISIBLE else View.GONE
        b.tvCallDetailError.text = error
        b.btnCallDetailSwap.isEnabled = !state.busy
        b.btnCallDetailRerun.isEnabled = !state.busy
        val d = state.detail ?: return
        renderHeader(d)
        renderAi(d)
        renderCoverage(d)
        renderTranscript(state.transcript)
        b.btnCallDetailRerun.visibility = if (CallDetailParser.canRerun(d, state.transcript) && (leadId ?: d.leadId) != null) View.VISIBLE else View.GONE
        val hasRecording = !d.call.recordingUrl.isNullOrBlank()
        b.btnCallDetailPlay.isEnabled = hasRecording
        b.btnCallDetailPlay.alpha = if (hasRecording) 1f else 0.4f
        if (!hasRecording && player == null) b.tvCallDetailTime.text = "No recording for this call"
        else if (player == null) b.tvCallDetailTime.text = "Tap play to listen"
    }

    private fun renderHeader(d: CallDetail) {
        val b = binding
        b.tvCallDetailName.text = d.clientName ?: "Customer"
        b.tvCallDetailTitle.text = listOfNotNull(
            CallTalkTime.directionLabel(d.call),
            d.call.callAt?.let(MyWorkFormat::clock),
            d.phone?.let(MyWorkFormat::maskPhone),
        ).joinToString(" · ")
        b.tvCallDetailMeta.text = listOfNotNull(
            CallTalkTime.statusLabel(d.call),
            CallTalkTime.label(d.call),
            d.call.agentName,
            d.hangupBy?.let { "Hung up by ${it.lowercase(Locale.US)}" },
        ).joinToString(" · ")
    }

    private fun renderAi(d: CallDetail) {
        val b = binding
        val has = d.summary != null || d.decisionAction != null || d.agentScore != null
        b.callDetailAiCard.visibility = if (has) View.VISIBLE else View.GONE
        if (!has) return
        val chips = buildList {
            d.decisionAction?.let { add(MyWorkFormat.Chip(pretty(it), MyWorkFormat.Tone.INFO)) }
            d.decisionTemperature?.let { t ->
                val tone = when (t.lowercase(Locale.US)) {
                    "hot" -> MyWorkFormat.Tone.ERROR
                    "warm" -> MyWorkFormat.Tone.WARNING
                    else -> MyWorkFormat.Tone.INFO
                }
                add(MyWorkFormat.Chip(pretty(t), tone))
            }
            d.decisionConfidence?.takeIf { it > 0 }?.let {
                add(MyWorkFormat.Chip("${Math.round(if (it <= 1) it * 100 else it)}% sure", MyWorkFormat.Tone.NEUTRAL))
            }
            d.sentiment?.let { add(MyWorkFormat.Chip(pretty(it), MyWorkFormat.Tone.NEUTRAL)) }
        }
        WorkChips.fill(b.callDetailAiChips, chips)
        b.tvCallDetailSummary.text = listOfNotNull(d.summary, d.decisionReason?.takeIf { it != d.summary }).joinToString("\n\n")
        b.tvCallDetailAgentScore.text = stat(d.agentScore, "Agent score")
        b.tvCallDetailQualityScore.text = stat(d.qualityScore, "Call quality")
        b.tvCallDetailCoverageScore.text = stat(d.infoGathering, "Question coverage")
        val next = listOfNotNull(
            d.nextStep?.let { "Next step: $it" },
            d.objections.takeIf { it.isNotEmpty() }?.let { "Objections: ${it.joinToString(", ")}" },
        )
        b.tvCallDetailNextStep.visibility = if (next.isEmpty()) View.GONE else View.VISIBLE
        b.tvCallDetailNextStep.text = next.joinToString("\n")
    }

    private fun stat(v: Double?, label: String): CharSequence {
        val n = v?.let { "%.1f".format(Locale.US, it) } ?: "–"
        return android.text.SpannableStringBuilder("$n\n$label").apply {
            setSpan(android.text.style.RelativeSizeSpan(1.4f), 0, n.length, 0)
            setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, n.length, 0)
        }
    }

    private fun renderCoverage(d: CallDetail) {
        val b = binding
        if (d.requiredCoverage.isEmpty()) {
            b.callDetailCoverage.visibility = View.GONE
            return
        }
        val rows = QuestionCoverage.rows(d.requiredCoverage)
        val missing = QuestionCoverage.criticalMissing(rows)
        b.callDetailCoverage.visibility = View.VISIBLE
        b.tvCallDetailCoverageTitle.text = if (missing > 0) "Question coverage · $missing critical missing" else "Question coverage"
        b.callDetailCoverageRows.removeAllViews()
        rows.forEach { row ->
            val line = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            line.addView(TextView(requireContext()).apply {
                text = if (row.field.critical) "${row.field.label} *" else row.field.label
                setTextAppearance(R.style.TextAppearance_Mconnect_BodySmall)
                setTextColor(WorkChips.color(context, R.attr.colorForegroundPrimary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val tone = when (row.status) {
                "collected" -> MyWorkFormat.Tone.SUCCESS
                "partial" -> MyWorkFormat.Tone.WARNING
                "na" -> MyWorkFormat.Tone.NEUTRAL
                else -> if (row.field.critical) MyWorkFormat.Tone.ERROR else MyWorkFormat.Tone.NEUTRAL
            }
            line.addView(WorkChips.make(requireContext(), MyWorkFormat.Chip(QuestionCoverage.label(row.status), tone)))
            b.callDetailCoverageRows.addView(line)
        }
    }

    private fun renderTranscript(t: TranscriptData?) {
        val b = binding
        val turns = t?.let(TranscriptSpeakers::turns).orEmpty()
        val fallback = t?.fullText?.takeIf { turns.isEmpty() }
        val status = t?.status?.lowercase(Locale.US)
        b.callDetailTranscript.visibility = if (t != null) View.VISIBLE else View.GONE
        if (t == null) return
        b.tvCallDetailTranscriptTitle.text = when {
            turns.isEmpty() && fallback == null && status in setOf("pending", "processing") -> "Transcript · in progress"
            turns.isEmpty() && fallback == null && status == "failed" -> "Transcript · failed"
            else -> "Transcript"
        }
        b.btnCallDetailSwap.visibility = if (t.id != null && TranscriptSpeakers.swappedAgentSpeakerId(t) != null) View.VISIBLE else View.GONE
        b.callDetailTurns.removeAllViews()
        if (fallback != null) {
            b.callDetailTurns.addView(TextView(requireContext()).apply {
                text = fallback
                setTextAppearance(R.style.TextAppearance_Mconnect_BodySmall)
                setTextColor(WorkChips.color(context, R.attr.colorForegroundPrimary))
            })
            return
        }
        turns.forEach { turn ->
            b.callDetailTurns.addView(LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(6))
                isClickable = true
                isFocusable = true
                setBackgroundResource(android.R.drawable.list_selector_background)
                addView(TextView(context).apply {
                    text = "${TranscriptSpeakers.clock(turn.startSec)}  ${turn.role}"
                    setTextAppearance(R.style.TextAppearance_Mconnect_LabelSmall)
                    setTextColor(WorkChips.color(context, if (turn.role == "Agent") R.attr.colorButtonPrimary else R.attr.colorSuccess))
                })
                addView(TextView(context).apply {
                    text = turn.text
                    setTextAppearance(R.style.TextAppearance_Mconnect_BodySmall)
                    setTextColor(WorkChips.color(context, R.attr.colorForegroundPrimary))
                    setPadding(0, dp(2), 0, 0)
                })
                setOnClickListener { turn.startSec?.let { seekTo((it * 1000).toLong()) } }
            })
        }
    }

    private fun togglePlay() {
        val p = player
        if (p != null) {
            if (p.isPlaying) p.pause() else {
                if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
                p.play()
            }
            return
        }
        startPlayback(0L)
    }

    private fun seekTo(ms: Long) {
        val p = player
        if (p == null) startPlayback(ms) else { p.seekTo(ms); if (!p.isPlaying) p.play() }
    }

    private fun startPlayback(positionMs: Long) {
        val raw = viewModel.state.value.detail?.call?.recordingUrl ?: return
        binding.tvCallDetailTime.text = "Loading recording…"
        binding.btnCallDetailPlay.isEnabled = false
        playbackLoadJob?.cancel()
        playbackLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            val url = runCatching { source.playableRecording(raw) }.getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                _binding?.let { b ->
                    b.btnCallDetailPlay.isEnabled = true
                    b.tvCallDetailTime.text = it.message ?: "Recording could not be opened"
                }
                return@launch
            } ?: return@launch
            if (!viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                context?.let { RecordingPlaybackCache.release(it, url) }
                return@launch
            }
            val b = _binding ?: return@launch
            val p = player ?: ExoPlayer.Builder(requireContext()).build().also { created ->
                player = created
                created.addListener(listener)
            }
            p.setMediaItem(MediaItem.fromUri(url), positionMs)
            p.setPlaybackSpeed(SPEEDS[speedIndex])
            p.prepare()
            p.play()
            b.btnCallDetailPlay.isEnabled = true
            b.seekCallDetail.isEnabled = true
            startProgress()
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val b = _binding ?: return
            b.btnCallDetailPlay.setImageResource(if (isPlaying) R.drawable.ic_dialer_pause else R.drawable.ic_dialer_play)
            b.btnCallDetailPlay.contentDescription = if (isPlaying) "Pause recording" else "Play recording"
        }

        override fun onPlayerError(error: PlaybackException) {
            val at = player?.currentPosition ?: 0L
            if (!retriedLink) {
                retriedLink = true
                startPlayback(at)
            } else {
                _binding?.tvCallDetailTime?.text = "Recording could not be played"
            }
        }
    }

    private fun startProgress() {
        progressJob?.cancel()
        progressJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                val p = player ?: break
                val dur = p.duration.takeIf { it > 0 } ?: 0L
                if (!userSeeking) {
                    binding.seekCallDetail.max = dur.toInt().coerceAtLeast(1)
                    binding.seekCallDetail.progress = p.currentPosition.toInt()
                    renderTime(p.currentPosition, dur)
                }
                delay(250)
            }
        }
    }

    private fun renderTime(pos: Long, dur: Long) {
        _binding?.tvCallDetailTime?.text = "${CallTalkTime.mmss((pos / 1000).toInt())} / ${if (dur > 0) CallTalkTime.mmss((dur / 1000).toInt()) else "–:––"}"
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % SPEEDS.size
        player?.setPlaybackSpeed(SPEEDS[speedIndex])
        binding.btnCallDetailSpeed.text = SPEED_LABELS[speedIndex]
    }

    private fun pretty(s: String) = s.replace('_', ' ').lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val ARG_CALL_ID = "callId"
        private const val ARG_LEAD_ID = "leadId"
        private val SPEEDS = floatArrayOf(1f, 1.5f, 2f)
        private val SPEED_LABELS = listOf("1x", "1.5x", "2x")

        fun newInstance(callId: String, leadId: String?) = CallDetailFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_CALL_ID, callId)
                putString(ARG_LEAD_ID, leadId)
            }
        }
    }
}
