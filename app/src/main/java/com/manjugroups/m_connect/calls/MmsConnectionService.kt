package com.manjugroups.m_connect.calls

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import androidx.annotation.RequiresApi
import com.manjugroups.m_connect.R

/**
 * Self-managed Telecom ConnectionService for the Mconnect line, so a Bluetooth
 * headset / car kit can answer, reject and hang up, and a SIM call holds the
 * Mconnect call like any other phone call.
 */
object TelecomCallAdapter {
    private const val TAG = "MmsTelecom"
    private const val ENABLED = true
    private const val ACCOUNT_ID = "mms-line"
    const val EXTRA_SESSION = "com.manjugroups.m_connect.calls.SESSION"
    const val EXTRA_NAME = "com.manjugroups.m_connect.calls.NAME"

    @Volatile private var connection: MmsConnection? = null
    @Volatile private var registeredHandle: PhoneAccountHandle? = null
    @Volatile private var disabled = false
    @Volatile private var outgoingRequestedFor: Long = -1

    fun isSupported(context: Context): Boolean {
        if (!ENABLED || disabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val pm = context.packageManager
        if (!pm.hasSystemFeature(PackageManager.FEATURE_CONNECTION_SERVICE)) return false
        return context.checkSelfPermission(Manifest.permission.MANAGE_OWN_CALLS) == PackageManager.PERMISSION_GRANTED
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun handle(context: Context): PhoneAccountHandle? {
        registeredHandle?.let { return it }
        if (!isSupported(context)) return null
        return try {
            val handle = PhoneAccountHandle(
                ComponentName(context, MmsConnectionService::class.java),
                ACCOUNT_ID,
            )
            val account = PhoneAccount.builder(handle, context.getString(R.string.app_name))
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_TEL, PhoneAccount.SCHEME_SIP))
                .build()
            telecom(context)?.registerPhoneAccount(account) ?: return null
            registeredHandle = handle
            handle
        } catch (e: Exception) {
            Log.w(TAG, "phone account registration failed; using notification calls only", e)
            disabled = true
            null
        }
    }

    private fun telecom(context: Context): TelecomManager? =
        context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager

    fun reportIncoming(context: Context, snapshot: CallSnapshot): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val handle = handle(context) ?: return false
        val tm = telecom(context) ?: return false
        return try {
            if (!tm.isIncomingCallPermitted(handle)) return false
            tm.addNewIncomingCall(handle, Bundle().apply {
                putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, address(snapshot))
                putLong(EXTRA_SESSION, snapshot.sessionId)
                putString(EXTRA_NAME, snapshot.title)
            })
            true
        } catch (e: Exception) {
            Log.w(TAG, "addNewIncomingCall refused", e)
            false
        }
    }

    fun onCallActive(context: Context, snapshot: CallSnapshot) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val current = connection
        if (current != null && current.sessionId == snapshot.sessionId) {
            current.activateFromApp()
            current.applyRoute(snapshot.route)
            return
        }
        if (snapshot.direction != CallDirection.OUTGOING || outgoingRequestedFor == snapshot.sessionId) return
        val handle = handle(context) ?: return
        val tm = telecom(context) ?: return
        try {
            if (!tm.isOutgoingCallPermitted(handle)) return
            outgoingRequestedFor = snapshot.sessionId
            tm.placeCall(address(snapshot), Bundle().apply {
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
                putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, Bundle().apply {
                    putLong(EXTRA_SESSION, snapshot.sessionId)
                    putString(EXTRA_NAME, snapshot.title)
                })
            })
        } catch (e: Exception) {
            Log.w(TAG, "placeCall refused", e)
        }
    }

    fun setHeld(sessionId: Long, held: Boolean) {
        val c = connection?.takeIf { it.sessionId == sessionId } ?: return
        if (held) c.holdFromApp() else c.activateFromApp()
    }

    fun applyRoute(route: CallAudioRoute): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val c = connection ?: return false
        if (c.state != Connection.STATE_ACTIVE && c.state != Connection.STATE_HOLDING) return false
        return c.applyRoute(route)
    }

    fun hasActiveConnection(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val c = connection ?: return false
        return c.state == Connection.STATE_ACTIVE || c.state == Connection.STATE_HOLDING
    }

    fun disconnect(sessionId: Long, reason: EndReason) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val c = connection?.takeIf { it.sessionId == sessionId } ?: return
        connection = null
        c.endFromApp(disconnectCause(reason))
    }

    internal fun attach(c: MmsConnection) {
        connection?.takeIf { it !== c }?.endFromApp(DisconnectCause(DisconnectCause.CANCELED))
        connection = c
    }

    internal fun detach(c: MmsConnection) {
        if (connection === c) connection = null
    }

    private fun address(snapshot: CallSnapshot): Uri =
        Uri.fromParts(PhoneAccount.SCHEME_TEL, snapshot.number?.filter { it.isDigit() || it == '+' }.orEmpty(), null)

    private fun disconnectCause(reason: EndReason): DisconnectCause = DisconnectCause(
        when (reason) {
            EndReason.COMPLETED, EndReason.NO_ANSWER -> DisconnectCause.REMOTE
            EndReason.CANCELLED -> DisconnectCause.LOCAL
            EndReason.MISSED -> DisconnectCause.MISSED
            EndReason.DECLINED -> DisconnectCause.REJECTED
            EndReason.FAILED -> DisconnectCause.ERROR
            EndReason.ANSWERED_ELSEWHERE -> DisconnectCause.ANSWERED_ELSEWHERE
        },
    )
}

@RequiresApi(Build.VERSION_CODES.O)
class MmsConnection(val sessionId: Long) : Connection() {

    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        connectionCapabilities = CAPABILITY_HOLD or CAPABILITY_SUPPORT_HOLD or CAPABILITY_MUTE
        audioModeIsVoip = true
    }

    fun activateFromApp() {
        if (state != STATE_ACTIVE && state != STATE_DISCONNECTED) setActive()
    }

    fun holdFromApp() {
        if (state == STATE_ACTIVE) setOnHold()
    }

    fun endFromApp(cause: DisconnectCause) {
        if (state == STATE_DISCONNECTED) return
        setDisconnected(cause)
        destroy()
        TelecomCallAdapter.detach(this)
    }

    @Suppress("DEPRECATION")
    fun applyRoute(route: CallAudioRoute): Boolean {
        val wanted = when (route) {
            CallAudioRoute.PHONE -> CallAudioState.ROUTE_WIRED_OR_EARPIECE
            CallAudioRoute.SPEAKER -> CallAudioState.ROUTE_SPEAKER
            CallAudioRoute.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
        }
        val supported = callAudioState?.supportedRouteMask ?: return false
        if (supported and wanted == 0) return false
        setAudioRoute(wanted)
        return true
    }

    override fun onShowIncomingCallUi() { CallManager.onTelecomShowIncomingUi(sessionId) }
    override fun onAnswer() { CallManager.onTelecomAnswer(sessionId) }
    override fun onAnswer(videoState: Int) { CallManager.onTelecomAnswer(sessionId) }
    override fun onReject() { CallManager.onTelecomReject(sessionId) }
    override fun onDisconnect() {
        CallManager.onTelecomDisconnect(sessionId)
        endFromApp(DisconnectCause(DisconnectCause.LOCAL))
    }
    override fun onAbort() {
        CallManager.onTelecomDisconnect(sessionId)
        endFromApp(DisconnectCause(DisconnectCause.CANCELED))
    }
    override fun onHold() {
        CallManager.onTelecomHold(sessionId, true)
        if (state == STATE_ACTIVE) setOnHold()
    }
    override fun onUnhold() {
        CallManager.onTelecomHold(sessionId, false)
        if (state == STATE_HOLDING) setActive()
    }
    override fun onSilence() { CallManager.onTelecomSilence(sessionId) }
}

@RequiresApi(Build.VERSION_CODES.O)
class MmsConnectionService : ConnectionService() {

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection {
        val session = request?.extras?.getLong(TelecomCallAdapter.EXTRA_SESSION, -1L) ?: -1L
        val snapshot = CallManager.state.value
        if (session < 0 || snapshot.sessionId != session ||
            (snapshot.phase != CallPhase.RINGING && snapshot.phase != CallPhase.ANSWERING)
        ) {
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED))
        }
        return MmsConnection(session).apply {
            request?.address?.let { setAddress(it, TelecomManager.PRESENTATION_ALLOWED) }
            setCallerDisplayName(snapshot.title, TelecomManager.PRESENTATION_ALLOWED)
            setRinging()
            TelecomCallAdapter.attach(this)
        }
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        Log.i("MmsTelecom", "incoming connection refused by Telecom; notification-only call")
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection {
        val outgoingExtras = request?.extras
        val session = outgoingExtras?.getLong(TelecomCallAdapter.EXTRA_SESSION, -1L)?.takeIf { it >= 0 }
            ?: outgoingExtras?.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS)
                ?.getLong(TelecomCallAdapter.EXTRA_SESSION, -1L)
            ?: -1L
        val snapshot = CallManager.state.value
        if (session < 0 || snapshot.sessionId != session || !snapshot.isLive) {
            return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED))
        }
        return MmsConnection(session).apply {
            request?.address?.let { setAddress(it, TelecomManager.PRESENTATION_ALLOWED) }
            setCallerDisplayName(snapshot.title, TelecomManager.PRESENTATION_ALLOWED)
            TelecomCallAdapter.attach(this)
            if (snapshot.phase == CallPhase.ACTIVE) setActive() else setDialing()
            if (snapshot.held) setOnHold()
        }
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        Log.i("MmsTelecom", "outgoing connection refused by Telecom; call continues without it")
    }
}
