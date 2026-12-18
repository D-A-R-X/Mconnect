package com.manjugroups.m_connect.calls

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.MobileDialerConfigResponse
import com.manjugroups.m_connect.ui.common.AppToast
import com.manjugroups.m_connect.ui.common.pushDetail
import com.manjugroups.m_connect.ui.common.toastSafe
import com.manjugroups.m_connect.ui.telecaller.DialerFragment
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Places a lead call on the Mconnect line — straight to the native
 * [InCallActivity] (WhatsApp-style), with no intermediate dial pad.
 */
class MmsCallLauncher(private val fragment: Fragment) {

    private var pending: Pair<LeadCallRequest, MobileDialerConfigResponse>? = null
    private var busy = false
    private var lease: Long? = null
    private var initiatingToken: String? = null
    private var initiatingAdmission: () -> Boolean = { true }

    init {
        fragment.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                pending = null
                releasePreparation()
            }
        })
    }

    private fun releasePreparation() {
        lease?.let { CallPreparationGate.shared.release(it) }
        lease = null
        busy = false
    }

    private fun sessionCurrent() = !initiatingToken.isNullOrBlank() &&
        initiatingAdmission() &&
        fragment.context?.let { SessionManager(it).token == initiatingToken } == true

    private val micPermission = fragment.registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val next = pending
        pending = null
        if (!fragment.isAdded || next == null || !sessionCurrent()) {
            releasePreparation()
            return@registerForActivityResult
        }
        if (granted) {
            start(next.first, next.second)
        } else {
            fragment.toastSafe("Microphone permission is needed for Mconnect calls", AppToast.LENGTH_LONG)
            releasePreparation()
        }
    }

    fun call(request: LeadCallRequest, admission: () -> Boolean = { true }): Boolean {
        if (busy || !fragment.isAdded || !admission()) return false
        val context = fragment.requireContext()
        val live = CallManager.state.value
        if (live.isLive) {
            context.startActivity(InCallActivity.intent(context, InCallActivity.ACTION_SHOW))
            return false
        }
        lease = CallPreparationGate.shared.acquire() ?: return false
        initiatingToken = SessionManager(context).token
        initiatingAdmission = admission
        busy = true
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val config = fetchConfig()
                val decision = LeadCallRouting.decide(
                    configReachable = config != null,
                    configured = config?.configured == true,
                    hasToken = !config?.mapping?.token.isNullOrBlank(),
                    hasExtension = !config?.mapping?.extension.isNullOrBlank(),
                    dialerGate = true,
                )
                if (!fragment.isAdded || !sessionCurrent()) return@launch
                if (config != null && !OutboundDialerAccess.permits(config, initiatingToken)) {
                    fragment.toastSafe(OutboundDialerAccess.DENIED, AppToast.LENGTH_LONG)
                    return@launch
                }
                when (decision.route) {
                    LeadCallRoute.SIM -> fragment.toastSafe(OutboundDialerAccess.DENIED, AppToast.LENGTH_LONG)
                    LeadCallRoute.UNAVAILABLE ->
                        fragment.toastSafe(decision.note ?: LeadCallRouting.UNAVAILABLE_NOTE, AppToast.LENGTH_LONG)
                    LeadCallRoute.MMS -> {
                        val cfg = config ?: return@launch
                        if (hasMic()) {
                            start(request, cfg)
                        } else {
                            pending = request to cfg
                            micPermission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                }
            } finally {
                if (pending == null) releasePreparation()
            }
        }
        return true
    }

    /** Show the live native in-call screen if a call is active, else open DialerFragment. */
    fun showDialer() {
        val context = fragment.context ?: return
        CallManager.init(context)
        if (CallManager.state.value.isLive) {
            context.startActivity(InCallActivity.intent(context, InCallActivity.ACTION_SHOW))
        } else {
            fragment.pushDetail(DialerFragment())
        }
    }

    private fun start(request: LeadCallRequest, config: MobileDialerConfigResponse) {
        val activity = fragment.activity
        if (activity == null || !sessionCurrent()) { releasePreparation(); return }
        releasePreparation()
        CallManager.startLeadCall(activity, request, config)?.let { message ->
            fragment.toastSafe(message, AppToast.LENGTH_LONG)
        } ?: FullScreenIntentGate.offerOnce(activity)
    }

    private fun hasMic(): Boolean = ContextCompat.checkSelfPermission(
        fragment.requireContext(),
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    private suspend fun fetchConfig(): MobileDialerConfigResponse? {
        val session = SessionManager(fragment.requireContext())
        if (!session.isLoggedIn) return null
        val api = ApiService.create()
        val token = initiatingToken
        val bearer = session.bearerToken
        val ticket = OutboundDialerAccess.begin()
        repeat(2) { attempt ->
            if (!sessionCurrent()) throw kotlinx.coroutines.CancellationException("Session changed")
            val result = try { api.getMobileDialerConfig(bearer) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { null }
            if (!sessionCurrent()) throw kotlinx.coroutines.CancellationException("Session changed")
            result?.let { OutboundDialerAccess.observed(ticket, token, it); return it }
            if (attempt == 0) delay(1_000)
        }
        OutboundDialerAccess.observed(ticket, token, null)
        return null
    }
}
