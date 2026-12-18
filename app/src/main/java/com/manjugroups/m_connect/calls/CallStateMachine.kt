package com.manjugroups.m_connect.calls

/**
 * The phone-call model behind [CallManager]. Pure Kotlin (no Android types)
 * so every transition is unit-tested.
 *
 * One call at a time, like the web dialer: a second incoming push while a call
 * is live does not replace it (its notification still shows silently).
 */

/** Why a call was placed; recorded with core `calls/tagPurpose`. */
enum class CallPurpose(val wire: String) {
    SUPPORT("support"),
    LEAD_FOLLOW_UP("lead_follow_up");

    companion object {
        fun fromWire(value: String?): CallPurpose? = entries.firstOrNull { it.wire == value }
    }
}

enum class CallDirection { INCOMING, OUTGOING }

/** Where the call was first seen. Only PUSH calls ring and get a missed-call notice. */
enum class CallSource { PUSH, BRIDGE, APP }

enum class CallPhase {
    IDLE,
    /** Incoming and not answered yet. */
    RINGING,
    /** Answer pressed; waiting for the softphone to connect the media. */
    ANSWERING,
    /** Outgoing lead call: resolving the target before dialing. */
    PREPARING,
    /** Outgoing call sent to the softphone, remote not answered yet. */
    DIALING,
    ACTIVE,
    ENDED;

    val isLive: Boolean get() = this != IDLE && this != ENDED
}

enum class EndReason { COMPLETED, MISSED, DECLINED, NO_ANSWER, FAILED, ANSWERED_ELSEWHERE, CANCELLED }

/** Names match the strings ModernDialerCallService accepts in EXTRA_AUDIO_ROUTE. */
enum class CallAudioRoute { PHONE, SPEAKER, BLUETOOTH }

data class CallSnapshot(
    /** Bumped for every new call, so delayed work for an old call can tell it is stale. */
    val sessionId: Long = 0,
    val phase: CallPhase = CallPhase.IDLE,
    val direction: CallDirection? = null,
    val source: CallSource? = null,
    /** Server call id from the incoming push (api/mobile/dialer/calls/{callId}). */
    val serverCallId: String? = null,
    val eventId: String? = null,
    val number: String? = null,
    val displayName: String? = null,
    val purpose: CallPurpose? = null,
    val leadId: String? = null,
    val muted: Boolean = false,
    val held: Boolean = false,
    val route: CallAudioRoute = CallAudioRoute.PHONE,
    val startedAt: Long = 0,
    val answeredAt: Long? = null,
    val endedAt: Long? = null,
    val endReason: EndReason? = null,
    /** A short message for the in-call screen (an error, or why the call ended). */
    val message: String? = null,
    val ringExpiresAt: String? = null,
) {
    /** Compatibility alias for My Work screens & Recents store. */
    val seq: Long get() = sessionId
    val failed: Boolean get() = endReason == EndReason.FAILED && answeredAt == null
    val isLive: Boolean get() = phase.isLive
    val title: String
        get() = displayName?.replace('_', ' ')?.trim()?.takeIf { it.isNotBlank() }
            ?: number?.takeIf { it.isNotBlank() }
            ?: if (direction == CallDirection.INCOMING) "Incoming call" else "Mconnect call"
}

sealed class CallInput {
    data class IncomingPush(
        val serverCallId: String,
        val eventId: String?,
        val number: String?,
        val displayName: String?,
        val expiresAt: String?,
        val now: Long,
    ) : CallInput()

    /** The softphone itself reported an incoming call (Dialer screen open). */
    data class BridgeIncoming(val number: String?, val now: Long) : CallInput()

    data class OutgoingPrepare(
        val number: String?,
        val displayName: String?,
        val purpose: CallPurpose?,
        val leadId: String?,
        val now: Long,
    ) : CallInput()

    data class OutgoingDial(
        val number: String,
        val displayName: String?,
        val purpose: CallPurpose?,
        val source: CallSource,
        val now: Long,
        val leadId: String? = null,
    ) : CallInput()

    data class Ringing(val to: String?, val now: Long) : CallInput()
    object AnswerRequested : CallInput()
    object PickedUp : CallInput()
    data class Answered(val now: Long) : CallInput()

    enum class EndKind { NORMAL, FAILED, SUPPRESSED }
    data class Ended(val kind: EndKind, val message: String?, val now: Long) : CallInput()

    /** The server's dialer-call-ended push. */
    data class RemoteEnded(val serverCallId: String?, val answeredElsewhere: Boolean, val now: Long) : CallInput()
    data class RingTimeout(val serverCallId: String?, val now: Long) : CallInput()
    data class Declined(val now: Long) : CallInput()
    data class HangupRequested(val now: Long) : CallInput()
    data class Failed(val message: String, val now: Long) : CallInput()
    data class MuteChanged(val muted: Boolean) : CallInput()
    data class HoldChanged(val held: Boolean) : CallInput()
    data class RouteChanged(val route: CallAudioRoute) : CallInput()
    data class Reset(val sessionId: Long) : CallInput()
}

object CallStateMachine {

    fun reduce(state: CallSnapshot, input: CallInput): CallSnapshot = when (input) {
        is CallInput.IncomingPush -> when {
            state.isLive && state.serverCallId == input.serverCallId -> state.copy(
                eventId = input.eventId ?: state.eventId,
                number = input.number?.takeIf { it.isNotBlank() } ?: state.number,
                displayName = input.displayName?.takeIf { it.isNotBlank() } ?: state.displayName,
                ringExpiresAt = input.expiresAt ?: state.ringExpiresAt,
            )
            state.phase == CallPhase.RINGING && state.source == CallSource.BRIDGE -> state.copy(
                source = CallSource.PUSH,
                serverCallId = input.serverCallId,
                eventId = input.eventId,
                number = input.number?.takeIf { it.isNotBlank() } ?: state.number,
                displayName = input.displayName?.takeIf { it.isNotBlank() } ?: state.displayName,
                ringExpiresAt = input.expiresAt,
            )
            state.isLive -> state
            else -> CallSnapshot(
                sessionId = state.sessionId + 1,
                phase = CallPhase.RINGING,
                direction = CallDirection.INCOMING,
                source = CallSource.PUSH,
                serverCallId = input.serverCallId,
                eventId = input.eventId,
                number = input.number,
                displayName = input.displayName,
                route = state.route,
                startedAt = input.now,
                ringExpiresAt = input.expiresAt,
            )
        }

        is CallInput.BridgeIncoming -> if (state.isLive) {
            if (state.direction == CallDirection.INCOMING && state.number.isNullOrBlank()) {
                state.copy(number = input.number)
            } else {
                state
            }
        } else {
            CallSnapshot(
                sessionId = state.sessionId + 1,
                phase = CallPhase.RINGING,
                direction = CallDirection.INCOMING,
                source = CallSource.BRIDGE,
                number = input.number,
                route = state.route,
                startedAt = input.now,
            )
        }

        is CallInput.OutgoingPrepare -> if (state.isLive) state else CallSnapshot(
            sessionId = state.sessionId + 1,
            phase = CallPhase.PREPARING,
            direction = CallDirection.OUTGOING,
            source = CallSource.APP,
            number = input.number,
            displayName = input.displayName,
            purpose = input.purpose,
            leadId = input.leadId,
            route = state.route,
            startedAt = input.now,
        )

        is CallInput.OutgoingDial -> when (state.phase) {
            CallPhase.PREPARING -> state.copy(
                phase = CallPhase.DIALING,
                number = input.number,
                displayName = input.displayName?.takeIf { it.isNotBlank() } ?: state.displayName,
                purpose = input.purpose ?: state.purpose,
                leadId = input.leadId ?: state.leadId,
            )
            CallPhase.IDLE, CallPhase.ENDED -> CallSnapshot(
                sessionId = state.sessionId + 1,
                phase = CallPhase.DIALING,
                direction = CallDirection.OUTGOING,
                source = input.source,
                number = input.number,
                displayName = input.displayName,
                purpose = input.purpose,
                leadId = input.leadId,
                route = state.route,
                startedAt = input.now,
            )
            else -> state
        }

        is CallInput.Ringing -> when (state.phase) {
            CallPhase.IDLE, CallPhase.ENDED -> CallSnapshot(
                sessionId = state.sessionId + 1,
                phase = CallPhase.DIALING,
                direction = CallDirection.OUTGOING,
                source = CallSource.BRIDGE,
                number = input.to,
                route = state.route,
                startedAt = input.now,
            )
            CallPhase.PREPARING -> state.copy(phase = CallPhase.DIALING, number = input.to ?: state.number)
            CallPhase.DIALING -> if (state.number.isNullOrBlank()) state.copy(number = input.to) else state
            else -> state
        }

        CallInput.AnswerRequested ->
            if (state.phase == CallPhase.RINGING) state.copy(phase = CallPhase.ANSWERING) else state

        CallInput.PickedUp ->
            if (state.phase == CallPhase.RINGING) state.copy(phase = CallPhase.ANSWERING) else state

        is CallInput.Answered -> when (state.phase) {
            CallPhase.RINGING, CallPhase.ANSWERING, CallPhase.PREPARING, CallPhase.DIALING ->
                state.copy(phase = CallPhase.ACTIVE, answeredAt = state.answeredAt ?: input.now)
            else -> state
        }

        is CallInput.Ended -> if (!state.isLive) state else end(
            state,
            reason = when (input.kind) {
                CallInput.EndKind.SUPPRESSED -> EndReason.MISSED
                CallInput.EndKind.FAILED -> when {
                    state.answeredAt != null -> EndReason.COMPLETED
                    state.direction == CallDirection.INCOMING -> EndReason.MISSED
                    else -> EndReason.FAILED
                }
                CallInput.EndKind.NORMAL -> naturalEnd(state)
            },
            message = input.message,
            now = input.now,
        )

        is CallInput.RemoteEnded -> when {
            !state.isLive -> state
            input.serverCallId != null && state.serverCallId != null && input.serverCallId != state.serverCallId -> state
            state.phase == CallPhase.RINGING -> end(
                state,
                if (input.answeredElsewhere) EndReason.ANSWERED_ELSEWHERE else EndReason.MISSED,
                null,
                input.now,
            )
            else -> end(state, naturalEnd(state), null, input.now)
        }

        is CallInput.RingTimeout -> when {
            state.phase != CallPhase.RINGING -> state
            input.serverCallId != null && state.serverCallId != null && input.serverCallId != state.serverCallId -> state
            else -> end(state, EndReason.MISSED, null, input.now)
        }

        is CallInput.Declined -> when (state.phase) {
            CallPhase.RINGING, CallPhase.ANSWERING -> end(state, EndReason.DECLINED, null, input.now)
            else -> state
        }

        is CallInput.HangupRequested -> when {
            !state.isLive -> state
            state.phase == CallPhase.RINGING -> end(state, EndReason.DECLINED, null, input.now)
            state.answeredAt != null -> end(state, EndReason.COMPLETED, null, input.now)
            else -> end(state, EndReason.CANCELLED, null, input.now)
        }

        is CallInput.Failed -> if (!state.isLive) state else end(state, EndReason.FAILED, input.message, input.now)

        is CallInput.MuteChanged -> if (state.isLive) state.copy(muted = input.muted) else state
        is CallInput.HoldChanged -> if (state.isLive) state.copy(held = input.held) else state
        is CallInput.RouteChanged -> state.copy(route = input.route)

        is CallInput.Reset ->
            if (state.phase == CallPhase.ENDED && state.sessionId == input.sessionId) {
                CallSnapshot(sessionId = state.sessionId, route = CallAudioRoute.PHONE)
            } else {
                state
            }
    }

    private fun naturalEnd(state: CallSnapshot): EndReason = when {
        state.answeredAt != null -> EndReason.COMPLETED
        state.direction == CallDirection.INCOMING -> EndReason.MISSED
        else -> EndReason.NO_ANSWER
    }

    private fun end(state: CallSnapshot, reason: EndReason, message: String?, now: Long) = state.copy(
        phase = CallPhase.ENDED,
        endReason = reason,
        endedAt = now,
        message = message ?: state.message,
        held = false,
    )
}

/** Side effects [CallManager] runs after a transition. */
sealed class CallEffect {
    object ShowBridgeIncoming : CallEffect()
    object CancelBridgeIncoming : CallEffect()
    object PostIncomingNotification : CallEffect()
    object CancelIncomingNotification : CallEffect()
    object ReportIncomingToTelecom : CallEffect()
    object ScheduleRingTimeout : CallEffect()
    object CallBecameActive : CallEffect()
    object UpdateOngoingNotification : CallEffect()
    object UpdateProximity : CallEffect()
    data class TelecomHold(val held: Boolean) : CallEffect()
    data class CallEnded(val reason: EndReason) : CallEffect()
    object PostMissedCall : CallEffect()
    object ScheduleReset : CallEffect()
}

object CallEffects {

    fun between(old: CallSnapshot, new: CallSnapshot): List<CallEffect> {
        val effects = mutableListOf<CallEffect>()
        val sameCall = old.sessionId == new.sessionId
        val newRing = new.phase == CallPhase.RINGING && new.source == CallSource.PUSH &&
            (!sameCall || old.phase != CallPhase.RINGING || old.source != CallSource.PUSH)
        if (newRing) {
            effects += CallEffect.PostIncomingNotification
            effects += CallEffect.ReportIncomingToTelecom
            effects += CallEffect.ScheduleRingTimeout
        }
        val newBridgeRing = new.phase == CallPhase.RINGING && new.source == CallSource.BRIDGE &&
            new.direction == CallDirection.INCOMING &&
            (!sameCall || old.phase != CallPhase.RINGING || old.source != CallSource.BRIDGE)
        if (newBridgeRing) effects += CallEffect.ShowBridgeIncoming
        if (sameCall && old.phase == CallPhase.RINGING && new.phase != CallPhase.RINGING) {
            effects += if (old.source == CallSource.BRIDGE) CallEffect.CancelBridgeIncoming else CallEffect.CancelIncomingNotification
        }
        if (new.phase == CallPhase.ACTIVE && (old.phase != CallPhase.ACTIVE || !sameCall)) {
            effects += CallEffect.CallBecameActive
        }
        if (new.isLive && new.phase != CallPhase.RINGING) {
            val changed = !sameCall || old.phase != new.phase || old.muted != new.muted ||
                old.held != new.held || old.number != new.number || old.displayName != new.displayName
            if (changed) effects += CallEffect.UpdateOngoingNotification
            if (!sameCall || old.phase != new.phase || old.route != new.route || old.held != new.held) {
                effects += CallEffect.UpdateProximity
            }
        }
        if (sameCall && new.isLive && old.held != new.held) {
            effects += CallEffect.TelecomHold(new.held)
        }
        if (sameCall && old.isLive && new.phase == CallPhase.ENDED) {
            val reason = new.endReason ?: EndReason.COMPLETED
            effects += CallEffect.CallEnded(reason)
            effects += CallEffect.UpdateProximity
            val missedIncoming = new.source == CallSource.PUSH ||
                (new.source == CallSource.BRIDGE && new.direction == CallDirection.INCOMING)
            if (reason == EndReason.MISSED && missedIncoming) effects += CallEffect.PostMissedCall
            effects += CallEffect.ScheduleReset
        }
        return effects
    }
}
