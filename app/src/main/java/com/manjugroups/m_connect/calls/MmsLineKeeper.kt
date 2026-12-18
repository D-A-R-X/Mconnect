package com.manjugroups.m_connect.calls

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.geotrack.AttendanceTrackingGate
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.MobileDialerConfigResponse
import kotlinx.coroutines.launch

/**
 * Keeps the Mconnect softphone line on from clock-in to clock-out when the
 * user has an active dialer mapping, so incoming calls ring even when the
 * dial pad is closed or the phone is locked.
 */
object MmsLineKeeper {
    private const val TAG = "MmsLineKeeper"
    private const val PREFS = "mms_line_keeper"
    private const val KEY_OFF_UNTIL_CLOCK_IN = "off_until_clock_in"

    enum class Decision { KEEP_ON, TURN_OFF, LEAVE_AS_IS }

    fun decide(
        loggedIn: Boolean,
        userTurnedOff: Boolean,
        lineUsable: Boolean?,
        clockedIn: Boolean?,
    ): Decision = when {
        !loggedIn || userTurnedOff -> Decision.TURN_OFF
        lineUsable == false -> Decision.TURN_OFF
        clockedIn == false -> Decision.TURN_OFF
        clockedIn == true && lineUsable == true -> Decision.KEEP_ON
        else -> Decision.LEAVE_AS_IS
    }

    fun isTurnedOffByUser(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_OFF_UNTIL_CLOCK_IN, false)

    private fun setTurnedOffByUser(context: Context, off: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_OFF_UNTIL_CLOCK_IN, off).apply()
    }

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    fun onPunchAsync(context: Context, punchedIn: Boolean) {
        val app = context.applicationContext
        scope.launch { runCatching { onPunch(app, punchedIn) } }
    }

    fun refreshAsync(context: Context) {
        val app = context.applicationContext
        scope.launch { runCatching { refresh(app) } }
    }

    suspend fun onPunch(context: Context, punchedIn: Boolean) {
        if (punchedIn) {
            setTurnedOffByUser(context, false)
            refresh(context, clockedInHint = true)
        } else {
            stop(context, "clock-out")
        }
    }

    fun turnOffUntilNextClockIn(context: Context) {
        setTurnedOffByUser(context, true)
        stop(context, "turned off by user")
    }

    suspend fun refresh(context: Context, clockedInHint: Boolean? = null) {
        val app = context.applicationContext
        val session = SessionManager(app)
        if (!session.isLoggedIn || isTurnedOffByUser(app)) {
            stop(app, "not eligible")
            return
        }
        val config = runCatching { ApiService.create().getMobileDialerConfig(session.bearerToken) }.getOrNull()
        val lineUsable = config?.let { OutboundDialerAccess.eligible(it) }
        val clockedIn = clockedInHint
            ?: runCatching { AttendanceTrackingGate.hasOpenSessionNow(session.bearerToken) }.getOrNull()
        when (decide(session.isLoggedIn, isTurnedOffByUser(app), lineUsable, clockedIn)) {
            Decision.KEEP_ON -> start(app, config!!)
            Decision.TURN_OFF -> stop(app, "clocked out or no line")
            Decision.LEAVE_AS_IS -> Unit
        }
    }

    private fun start(context: Context, config: MobileDialerConfigResponse) {
        MmsLineService.pendingConfig = config
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, MmsLineService::class.java))
        }.onFailure { Log.w(TAG, "could not start the line service", it) }
    }

    fun stop(context: Context, reason: String) {
        if (!MmsLineService.running) return
        Log.i(TAG, "line off ($reason)")
        runCatching {
            context.applicationContext.startService(
                Intent(context.applicationContext, MmsLineService::class.java).setAction(MmsLineService.ACTION_STOP),
            )
        }
    }
}
