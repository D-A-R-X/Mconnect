package com.manjugroups.m_connect.calls

import androidx.fragment.app.Fragment
import com.manjugroups.m_connect.notifications.DialerEvent
import com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge
import com.manjugroups.m_connect.ui.common.pushDetail
import com.manjugroups.m_connect.ui.common.toastSafe
import com.manjugroups.m_connect.ui.telecaller.DialerFragment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean

/*
 * MMS calling for the My Work screens (ported from Aivida Airix, which has its
 * own native call stack). MMS calls go through the existing Modern Dialer: the
 * screens open DialerFragment with the number filled in, the agent presses
 * Call there (Available status rules unchanged), and the dialer's WebView
 * bridge events drive [CallManager] so My Work knows when that call ended and
 * whether it was answered.
 */

enum class CallPhase(val isLive: Boolean) {
    IDLE(false),
    DIALING(true),
    RINGING(true),
    ACTIVE(true),
    ENDED(false),
}

enum class CallDirection { INCOMING, OUTGOING }

enum class CallPurpose { LEAD_FOLLOW_UP }

/** What a My Work row asks to call. */
data class LeadCallRequest(
    val leadId: String?,
    val knownPhone: String?,
    val displayName: String? = null,
    val purpose: CallPurpose? = null,
)

/**
 * The current (or last) dialer call. [seq] grows by one per call, so a screen
 * that was hidden while a call ran can still tell "this call ended and I
 * haven't handled it" when it comes back.
 */
data class CallSnapshot(
    val seq: Long = 0,
    val phase: CallPhase = CallPhase.IDLE,
    val direction: CallDirection = CallDirection.OUTGOING,
    val title: String = "",
    val number: String? = null,
    val leadId: String? = null,
    val startedAt: Long = 0,
    val answeredAt: Long? = null,
    val endedAt: Long? = null,
    val failed: Boolean = false,
) {
    val isLive: Boolean get() = phase.isLive
}

object CallManager {
    private val mutable = object {
        private val flow = MutableStateFlow(CallSnapshot())
        val asFlow: StateFlow<CallSnapshot> get() = flow
        var value: CallSnapshot
            get() = flow.value
            set(next) {
                val previous = flow.value
                flow.value = next
                runCatching { transitionObserver?.invoke(previous, next) }
            }
    }
    val state: StateFlow<CallSnapshot> = mutable.asFlow

    /** My Work Recents (its own store) listens to call start / end here. */
    @Volatile var transitionObserver: ((previous: CallSnapshot, next: CallSnapshot) -> Unit)? = null

    private val attached = AtomicBoolean(false)
    @Volatile private var pending: LeadCallRequest? = null
    @Volatile private var pendingAt: Long = 0

    /** Pending requests older than this don't label a later call. */
    private const val PENDING_TTL_MS = 10 * 60_000L

    private val listener: (DialerEvent) -> Unit = { event -> onEvent(event, System.currentTimeMillis()) }

    fun attach() {
        if (attached.compareAndSet(false, true)) ModernDialerWebViewBridge.addListener(listener)
    }

    /** The next outgoing call to [request]'s number belongs to that My Work row. */
    fun expect(request: LeadCallRequest, now: Long = System.currentTimeMillis()) {
        attach()
        pending = request
        pendingAt = now
    }

    private fun digits(value: String?): String = value?.filter { it.isDigit() }?.takeLast(10).orEmpty()

    private fun String?.payload(event: DialerEvent, key: String): String? =
        (event.payload[key] as? String)?.takeIf { it.isNotBlank() } ?: this

    internal fun onEvent(event: DialerEvent, now: Long) {
        val current = mutable.value
        when (event.type) {
            "call:ringing-out" -> {
                if (current.isLive) return
                val to = (event.payload["to"] as? String)?.takeIf { it.isNotBlank() }
                val request = pending?.takeIf {
                    now - pendingAt <= PENDING_TTL_MS &&
                        (to == null || digits(it.knownPhone).isEmpty() || digits(it.knownPhone) == digits(to))
                }
                pending = null
                mutable.value = CallSnapshot(
                    seq = current.seq + 1,
                    phase = CallPhase.DIALING,
                    direction = CallDirection.OUTGOING,
                    title = request?.displayName ?: to ?: "Customer",
                    number = to ?: request?.knownPhone,
                    leadId = request?.leadId,
                    startedAt = now,
                )
            }
            "call:incoming" -> {
                if (current.isLive) return
                val from = (event.payload["from"] as? String)?.takeIf { it.isNotBlank() }
                mutable.value = CallSnapshot(
                    seq = current.seq + 1,
                    phase = CallPhase.RINGING,
                    direction = CallDirection.INCOMING,
                    title = from ?: "Incoming call",
                    number = from,
                    startedAt = now,
                )
            }
            "call:answered" -> answered(current, now)
            "call:progress" -> when ((event.payload["status"] as? String ?: event.payload["state"] as? String)?.lowercase()) {
                "answered", "connected", "in-call", "active" -> answered(current, now)
                "ended", "completed", "hangup", "hung-up" -> end(current, now, failed = false)
                "failed", "busy", "rejected", "unavailable" -> end(current, now, failed = true)
            }
            "call:ended" -> end(current, now, failed = false)
            "call:error" -> end(current, now, failed = true)
            "call:incoming-suppressed" -> end(current, now, failed = true)
        }
    }

    private fun answered(current: CallSnapshot, now: Long) {
        if (!current.isLive) return
        mutable.value = current.copy(phase = CallPhase.ACTIVE, answeredAt = current.answeredAt ?: now)
    }

    private fun end(current: CallSnapshot, now: Long, failed: Boolean) {
        if (!current.isLive) return
        mutable.value = current.copy(phase = CallPhase.ENDED, endedAt = now, failed = failed && current.answeredAt == null)
    }

    /** Tests only: fresh state, and never touch the real dialer bridge (needs Android). */
    internal fun resetForTest() {
        transitionObserver = null
        mutable.value = CallSnapshot()
        pending = null
        pendingAt = 0
        attached.set(true)
    }
}

/**
 * Opens the MMS dialer with the customer's number filled in (same as My
 * Leads); the agent presses Call there. Returns false when there is no usable
 * number.
 */
class MmsCallLauncher(private val fragment: Fragment) {
    fun call(request: LeadCallRequest): Boolean {
        val phone = request.knownPhone?.filter { it.isDigit() }.orEmpty()
        if (phone.length < 10) {
            fragment.toastSafe("No valid phone number for this customer")
            return false
        }
        CallManager.expect(request)
        fragment.pushDetail(DialerFragment.newInstance(phone))
        return true
    }

    /** The dialer screen (an ongoing call shows there). */
    fun showDialer() {
        CallManager.attach()
        fragment.pushDetail(DialerFragment())
    }
}
