package com.manjugroups.m_connect.calls

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.databinding.ActivityInCallBinding
import com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge
import com.manjugroups.m_connect.ui.common.AppToast
import kotlinx.coroutines.launch

/**
 * Native WhatsApp-style in-call screen for Mconnect: opened for answered
 * incoming calls (ACTION_CONNECT), lead calls (ACTION_PLACE), bridge-ringing
 * calls (ACTION_SHOW / ACTION_ANSWER), and from the ongoing-call notification.
 */
class InCallActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.manjugroups.m_connect.util.FontScale.cap(newBase))
    }

    private lateinit var binding: ActivityInCallBinding
    private var pendingAction: String? = null
    private var transcriptExpanded = true
    private var lastTranscriptLines = 0
    private var finishPosted = false

    private val bluetoothPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) selectRoute(CallAudioRoute.BLUETOOTH)
        else AppToast.makeText(this, "Bluetooth permission is needed to use a headset", AppToast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CallManager.init(this)
        showOverLockScreen()
        binding = ActivityInCallBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdge()
        pendingAction = intent?.action

        binding.btnInCallHangup.setOnClickListener { CallManager.hangup(this) }
        binding.btnInCallAnswer.setOnClickListener { answer() }
        binding.btnInCallDecline.setOnClickListener { CallManager.hangup(this) }
        visitBooking.register()
        val openMidCallOutcome = View.OnClickListener { openOutcome(afterCall = false) }
        binding.btnInCallOutcome.setOnClickListener(openMidCallOutcome)
        binding.inCallOutcomeColumn.setOnClickListener(openMidCallOutcome)
        binding.btnInCallMute.setOnClickListener { CallManager.setMuted(!CallManager.state.value.muted) }
        binding.btnInCallHold.setOnClickListener { CallManager.setHeld(!CallManager.state.value.held) }
        binding.btnInCallAudio.setOnClickListener { onAudioTapped() }
        binding.btnInCallMinimize.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        binding.inCallTranscriptHeader.setOnClickListener {
            transcriptExpanded = !transcriptExpanded
            renderTranscript(CallManager.transcript.value)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (CallManager.state.value.isLive) moveTaskToBack(true) else finish()
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { CallManager.state.collect(::render) }
                launch { CallManager.transcript.collect(::renderTranscript) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action != ACTION_SHOW) pendingAction = intent.action
    }

    override fun onResume() {
        super.onResume()
        when (pendingAction) {
            ACTION_CONNECT -> CallManager.connectAnsweredCall(this)
            ACTION_PLACE -> CallManager.placePreparedCall(this)
            ACTION_ANSWER -> answer()
            ACTION_DECLINE -> CallManager.hangup(this)
        }
        pendingAction = null
    }

    private val micForAnswer = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) answerNow()
        else AppToast.makeText(this, "Allow the microphone to answer calls", AppToast.LENGTH_LONG).show()
    }

    private fun answer() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micForAnswer.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        answerNow()
    }

    private fun answerNow() {
        if (!CallManager.answerFromCallScreen(this)) {
            AppToast.makeText(this, "This call is no longer ringing", AppToast.LENGTH_SHORT).show()
        }
    }

    // ── Mid-call and post-call Outcome ───────────────────────────────────

    private val visitBooking = com.manjugroups.m_connect.ui.telecaller.outcome.VisitBookingHost(this)
    private var outcomeSheet: com.manjugroups.m_connect.ui.telecaller.outcome.CallOutcomeSheet? = null
    private val outcomeSaved = mutableSetOf<Long>()
    private val outcomePrompted = mutableSetOf<Long>()

    private fun outcomeTarget(): com.manjugroups.m_connect.telecaller.outcome.OutcomeTarget? {
        callerCard?.item
            ?.takeIf { it.kind != "call_review" || com.manjugroups.m_connect.telecaller.outcome.OutcomeRules.reviewReady(it) }
            ?.let { com.manjugroups.m_connect.telecaller.outcome.OutcomeTarget.from(it) }
            ?.let { return it }
        val snap = CallManager.state.value
        val fallbackLeadId = callerCard?.leadId?.takeIf { it.isNotBlank() } ?: snap.leadId?.takeIf { it.isNotBlank() } ?: return null
        return com.manjugroups.m_connect.telecaller.outcome.OutcomeTarget(
            leadId = fallbackLeadId,
            customerName = callerCard?.name?.takeIf { it.isNotBlank() } ?: snap.title,
            source = com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat.OutcomeSource(),
            phone = snap.number,
            coreLeadId = fallbackLeadId,
        )
    }

    private fun openOutcome(afterCall: Boolean) {
        if (outcomeSheet != null || isFinishing) return
        val target = outcomeTarget() ?: run {
            if (!afterCall) AppToast.makeText(this, "Outcome is only available for linked customer calls", AppToast.LENGTH_SHORT).show()
            return
        }
        val session = CallManager.state.value.sessionId
        if (afterCall) outcomePrompted += session
        binding.root.removeCallbacks(finishRunnable)
        finishPosted = false
        val sheet = com.manjugroups.m_connect.ui.telecaller.outcome.CallOutcomeSheet(
            this, lifecycleScope, target,
            onSaved = { receipt ->
                outcomeSaved += session
                CallOutcomeLedger.markSaved(session)
                AppToast.makeText(
                    this,
                    if (receipt.workItemAlreadyClosed != null) "Outcome saved (the task was already closed)" else "Outcome saved",
                    AppToast.LENGTH_SHORT,
                ).show()
            },
            onClosed = {
                outcomeSheet = null
                if (!CallManager.state.value.isLive) finishSoon(0L) else render(CallManager.state.value)
            },
            onBookVisit = visitBooking::book,
        )
        outcomeSheet = sheet
        sheet.show()
    }

    private fun shouldPromptOutcome(snapshot: CallSnapshot): Boolean =
        snapshot.phase == CallPhase.ENDED && snapshot.answeredAt != null &&
            snapshot.direction == CallDirection.INCOMING &&
            snapshot.sessionId !in outcomeSaved && snapshot.sessionId !in outcomePrompted &&
            contextForSession == snapshot.sessionId && outcomeTarget() != null

    private var contextForSession = -1L
    private var callerCard: IncomingCallerCard? = null

    private fun loadCallerContext(snapshot: CallSnapshot) {
        if (contextForSession == snapshot.sessionId || snapshot.phase == CallPhase.IDLE) return
        contextForSession = snapshot.sessionId
        callerCard = null
        val session = snapshot.sessionId
        val number = snapshot.number
        lifecycleScope.launch {
            val card = IncomingCallerContext.lookup(applicationContext, number)
            if (contextForSession != session) return@launch
            callerCard = card
            render(CallManager.state.value)
        }
    }

    private fun renderCallerCard(snapshot: CallSnapshot) {
        val card = callerCard?.takeIf { contextForSession == snapshot.sessionId }
        val canOutcome = snapshot.isLive && snapshot.phase != CallPhase.RINGING && outcomeTarget() != null
        binding.inCallOutcomeColumn.visibility = if (canOutcome) View.VISIBLE else View.GONE
        binding.inCallContextCard.visibility = if (card != null && snapshot.phase != CallPhase.ENDED) View.VISIBLE else View.GONE
        if (card == null) return
        if (!card.name.isNullOrBlank() && snapshot.displayName.isNullOrBlank()) binding.tvInCallName.text = card.name
        binding.tvInCallContextTag.text = card.tag
        val rows = binding.inCallContextRows
        rows.removeAllViews()
        card.rows.forEach { (label, value) ->
            rows.addView(android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                setPadding(0, dp(3), 0, dp(3))
                addView(android.widget.TextView(this@InCallActivity).apply {
                    text = label
                    setTextAppearance(R.style.TextAppearance_Mconnect_BodySmall)
                    setTextColor(ContextCompat.getColor(this@InCallActivity, R.color.call_screen_muted))
                }, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(android.widget.TextView(this@InCallActivity).apply {
                    text = value
                    setTextAppearance(R.style.TextAppearance_Mconnect_Label)
                    setTextColor(ContextCompat.getColor(this@InCallActivity, R.color.call_screen_on))
                })
            })
        }
        binding.tvInCallContextNote.text = card.note.orEmpty()
        binding.tvInCallContextNote.visibility = if (card.note.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        pulse?.cancel()
        pulse = null
        ModernDialerWebViewBridge.detachFromActivity(this)
        super.onDestroy()
    }

    private fun selectRoute(route: CallAudioRoute) {
        if (route == CallAudioRoute.BLUETOOTH &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        if (!CallManager.setAudioRoute(this, route)) {
            AppToast.makeText(this, "No Bluetooth call device is connected", AppToast.LENGTH_SHORT).show()
        }
    }

    private fun onAudioTapped() {
        val current = CallManager.state.value.route
        if (!CallAudio.hasBluetooth(this)) {
            selectRoute(if (current == CallAudioRoute.SPEAKER) CallAudioRoute.PHONE else CallAudioRoute.SPEAKER)
            return
        }
        fun label(route: CallAudioRoute, text: String) = if (route == current) "$text  ✓" else text
        com.manjugroups.m_connect.ui.common.AppBottomSheets.showOptions(
            this,
            "Audio output",
            listOf(
                com.manjugroups.m_connect.ui.common.AppBottomSheets.Option(
                    label(CallAudioRoute.PHONE, "Phone"), R.drawable.ic_dialer_earpiece,
                ) { selectRoute(CallAudioRoute.PHONE) },
                com.manjugroups.m_connect.ui.common.AppBottomSheets.Option(
                    label(CallAudioRoute.SPEAKER, "Speaker"), R.drawable.ic_dialer_speaker,
                ) { selectRoute(CallAudioRoute.SPEAKER) },
                com.manjugroups.m_connect.ui.common.AppBottomSheets.Option(
                    label(CallAudioRoute.BLUETOOTH, "Bluetooth"), R.drawable.ic_dialer_bluetooth,
                ) { selectRoute(CallAudioRoute.BLUETOOTH) },
            ),
        )
    }

    private fun render(snapshot: CallSnapshot) {
        if (snapshot.isLive) {
            if (finishPosted) {
                binding.root.removeCallbacks(finishRunnable)
                finishPosted = false
            }
        }
        if (snapshot.phase == CallPhase.IDLE) {
            if (pendingAction != ACTION_CONNECT && pendingAction != ACTION_PLACE && outcomeSheet == null) finishSoon(0L)
            return
        }
        val title = snapshot.title
        binding.tvInCallName.text = grouped(title)
        val initial = title.trim().firstOrNull()?.takeIf { it.isLetter() }?.uppercase()
        binding.tvInCallAvatar.text = initial.orEmpty()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            binding.tvInCallAvatar.foreground = if (initial == null) ContextCompat.getDrawable(this, R.drawable.ic_call_person) else null
            binding.tvInCallAvatar.foregroundGravity = android.view.Gravity.CENTER
        } else if (initial == null) {
            binding.tvInCallAvatar.text = "•"
        }
        val number = snapshot.number?.takeIf { it.isNotBlank() && it != title }
        binding.tvInCallNumber.text = number?.let(::grouped).orEmpty()
        binding.tvInCallNumber.visibility = if (number == null) View.GONE else View.VISIBLE

        binding.tvInCallStatus.text = when {
            snapshot.phase == CallPhase.ENDED && snapshot.endReason == EndReason.FAILED && !snapshot.message.isNullOrBlank() ->
                snapshot.message
            else -> CallNotifications.statusText(snapshot)
        }

        val answeredAt = snapshot.answeredAt
        if (snapshot.phase == CallPhase.ACTIVE && answeredAt != null) {
            binding.chInCallTimer.base = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - answeredAt)
            if (binding.chInCallTimer.visibility != View.VISIBLE) {
                binding.chInCallTimer.visibility = View.VISIBLE
                binding.chInCallTimer.start()
            }
        } else if (snapshot.phase != CallPhase.ENDED) {
            binding.chInCallTimer.stop()
            binding.chInCallTimer.visibility = View.GONE
        } else {
            binding.chInCallTimer.stop()
        }

        val ringingIn = snapshot.phase == CallPhase.RINGING && snapshot.direction == CallDirection.INCOMING
        binding.inCallIncomingActions.visibility = if (ringingIn) View.VISIBLE else View.GONE
        binding.inCallControls.visibility = if (ringingIn) View.GONE else View.VISIBLE
        binding.btnInCallHangup.visibility = if (ringingIn) View.GONE else View.VISIBLE
        if (ringingIn) binding.tvInCallStatus.text = "Incoming call · Mconnect line"
        loadCallerContext(snapshot)
        renderCallerCard(snapshot)

        val active = snapshot.phase == CallPhase.ACTIVE
        val live = snapshot.isLive
        setEnabled(binding.btnInCallMute, active)
        setEnabled(binding.btnInCallHold, active)
        setEnabled(binding.btnInCallAudio, live)
        setEnabled(binding.btnInCallHangup, live)
        binding.btnInCallMute.setImageResource(if (snapshot.muted) R.drawable.ic_dialer_mic_off else R.drawable.ic_dialer_mic)
        binding.tvInCallMuteLabel.text = if (snapshot.muted) "Unmute" else "Mute"
        binding.btnInCallMute.contentDescription = binding.tvInCallMuteLabel.text
        binding.btnInCallHold.setImageResource(if (snapshot.held) R.drawable.ic_dialer_play else R.drawable.ic_dialer_pause)
        binding.tvInCallHoldLabel.text = if (snapshot.held) "Resume" else "Hold"
        binding.btnInCallHold.contentDescription = binding.tvInCallHoldLabel.text
        setToggled(binding.btnInCallMute, snapshot.muted)
        setToggled(binding.btnInCallHold, snapshot.held)
        val (audioIcon, audioLabel) = when (snapshot.route) {
            CallAudioRoute.SPEAKER -> R.drawable.ic_dialer_speaker to "Speaker"
            CallAudioRoute.BLUETOOTH -> R.drawable.ic_dialer_bluetooth to "Bluetooth"
            CallAudioRoute.PHONE -> R.drawable.ic_dialer_earpiece to "Phone"
        }
        binding.btnInCallAudio.setImageResource(audioIcon)
        binding.tvInCallAudioLabel.text = audioLabel
        binding.btnInCallAudio.contentDescription = "Audio output: $audioLabel"
        setToggled(binding.btnInCallAudio, snapshot.route != CallAudioRoute.PHONE)

        setPulsing(
            snapshot.phase == CallPhase.PREPARING || snapshot.phase == CallPhase.DIALING ||
                snapshot.phase == CallPhase.RINGING || snapshot.phase == CallPhase.ANSWERING,
        )
        if (snapshot.phase == CallPhase.ENDED) {
            when {
                outcomeSheet != null -> Unit
                shouldPromptOutcome(snapshot) -> openOutcome(afterCall = true)
                else -> finishSoon(ENDED_LINGER_MS)
            }
        }
    }

    private fun renderTranscript(state: TranscriptState) {
        if (state.isEmpty) {
            binding.inCallTranscriptCard.visibility = View.GONE
            lastTranscriptLines = 0
            return
        }
        binding.inCallTranscriptCard.visibility = View.VISIBLE
        binding.tvInCallTranscriptStatus.text = state.status.takeIf { it != "idle" }.orEmpty()
        binding.svInCallTranscript.visibility = if (transcriptExpanded) View.VISIBLE else View.GONE
        binding.ivInCallTranscriptToggle.rotation = if (transcriptExpanded) 180f else 0f
        val lines = state.lines()
        binding.tvInCallTranscript.text = lines.joinToString("\n")
        if (transcriptExpanded && lines.size != lastTranscriptLines) {
            binding.svInCallTranscript.post { binding.svInCallTranscript.fullScroll(View.FOCUS_DOWN) }
        }
        lastTranscriptLines = lines.size
    }

    private fun setEnabled(button: ImageButton, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.45f
    }

    private fun setToggled(button: ImageButton, on: Boolean) {
        button.setBackgroundResource(if (on) R.drawable.bg_call_glass_round_on else R.drawable.bg_call_glass_round)
        button.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (on) R.color.call_screen_on_glass else R.color.call_screen_on),
        )
    }

    private fun applyEdgeToEdge() {
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val content = binding.inCallContent
        val baseTop = content.paddingTop
        val baseBottom = content.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, baseTop + bars.top, v.paddingRight, baseBottom + bars.bottom)
            insets
        }
    }

    private fun grouped(text: String): String {
        val digits = text.filter(Char::isDigit)
        return if (digits.length == 10 && text.all { it.isDigit() || it == ' ' || it == '+' }) {
            digits.substring(0, 5) + " " + digits.substring(5)
        } else {
            text
        }
    }

    private var pulse: android.animation.AnimatorSet? = null

    private fun setPulsing(on: Boolean) {
        if (on == (pulse != null)) return
        pulse?.cancel()
        pulse = null
        val rings = listOf(binding.inCallRingInner, binding.inCallRingOuter)
        if (!on) {
            rings.forEach { it.alpha = 0f; it.scaleX = 1f; it.scaleY = 1f }
            return
        }
        val anims = rings.mapIndexed { i, ring ->
            val sx = android.animation.ObjectAnimator.ofFloat(ring, View.SCALE_X, 0.86f, 1.42f)
            val sy = android.animation.ObjectAnimator.ofFloat(ring, View.SCALE_Y, 0.86f, 1.42f)
            val a = android.animation.ObjectAnimator.ofFloat(ring, View.ALPHA, 0.9f, 0f)
            listOf(sx, sy, a).forEach {
                it.duration = 1800
                it.repeatCount = android.animation.ValueAnimator.INFINITE
                it.startDelay = i * 900L
                it.interpolator = android.view.animation.DecelerateInterpolator()
            }
            listOf(sx, sy, a)
        }.flatten()
        pulse = android.animation.AnimatorSet().apply {
            playTogether(anims)
            start()
        }
    }

    private val finishRunnable = Runnable {
        finishPosted = false
        if (outcomeSheet != null) return@Runnable
        if (!isFinishing && !CallManager.state.value.isLive) finishAndRemoveTask()
    }

    private fun finishSoon(delayMs: Long) {
        if (finishPosted) return
        finishPosted = true
        binding.root.postDelayed(finishRunnable, delayMs)
    }

    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
    }

    companion object {
        const val ACTION_SHOW = "com.manjugroups.m_connect.calls.IN_CALL_SHOW"
        const val ACTION_CONNECT = "com.manjugroups.m_connect.calls.IN_CALL_CONNECT"
        const val ACTION_PLACE = "com.manjugroups.m_connect.calls.IN_CALL_PLACE"
        const val ACTION_ANSWER = "com.manjugroups.m_connect.calls.IN_CALL_ANSWER"
        const val ACTION_DECLINE = "com.manjugroups.m_connect.calls.IN_CALL_DECLINE"
        private const val ENDED_LINGER_MS = 1_200L

        fun intent(context: Context, action: String): Intent =
            Intent(context, InCallActivity::class.java).apply {
                this.action = action
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
    }
}
