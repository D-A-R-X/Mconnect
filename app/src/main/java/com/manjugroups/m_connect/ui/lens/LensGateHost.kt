package com.manjugroups.m_connect.ui.lens

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import kotlinx.coroutines.launch

/**
 * Puts the Lens enrollment gate over the whole app (MainActivity), the same way
 * the mandatory update page is laid over the window. While the server (or, right
 * after a restart, the last answer kept on the phone) says the staff member must
 * enroll or re-enroll, nothing else in Mconnect can be reached: touches are
 * swallowed and Back only leaves the app (it can't dismiss the gate). Rules:
 * [LensGatePolicy].
 */
class LensGateHost(private val activity: AppCompatActivity) {

    private val host: View = activity.layoutInflater.inflate(R.layout.view_lens_gate_host, null).also {
        activity.addContentView(
            it,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            // Close a capture screen inside the gate; otherwise leave the app
            // (it reopens on the gate). Never dismiss the gate itself.
            if (fragment()?.popChild() == true) return
            activity.moveTaskToBack(true)
        }
    }

    init {
        activity.onBackPressedDispatcher.addCallback(activity, backCallback)
    }

    /** Start watching the server's answer for this signed-in staff member. */
    fun start() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                LensMeStore.state.collect { evaluate() }
            }
        }
    }

    /** Re-read /api/lens/me (throttled) and re-decide: call from onResume. */
    fun refresh() {
        val session = SessionManager(activity)
        LensMeStore.refresh(activity, session.bearerToken, session.staffId)
        evaluate()
    }

    fun evaluate() {
        val session = SessionManager(activity)
        val staffId = session.staffId
        if (!session.isLoggedIn || staffId.isNullOrBlank()) {
            hide()
            return
        }
        val state = LensMeStore.state.value
        val mine = state.staffId == staffId
        val task = LensGatePolicy.required(
            serverAnswered = mine && state.answered,
            serverTask = if (mine) state.task else null,
            unsupported = mine && state.unsupported,
            cachedTask = LensMeStore.cachedTask(activity, staffId),
            online = isOnline(activity),
            readFailed = mine && state.failed,
        )
        if (task != null) show() else if (fragment()?.canDismiss() != false) hide()
    }

    private fun fragment(): LensGateFragment? =
        activity.supportFragmentManager.findFragmentById(R.id.lensGateContainer) as? LensGateFragment

    private fun show() {
        if (activity.supportFragmentManager.isStateSaved) return
        if (fragment() == null) {
            activity.supportFragmentManager.beginTransaction()
                .replace(R.id.lensGateContainer, LensGateFragment())
                .commitNowAllowingStateLoss()
        }
        host.visibility = View.VISIBLE
        backCallback.isEnabled = true
    }

    private fun hide() {
        backCallback.isEnabled = false
        host.visibility = View.GONE
        fragment()?.let {
            if (!activity.supportFragmentManager.isStateSaved) {
                activity.supportFragmentManager.beginTransaction().remove(it).commitNowAllowingStateLoss()
            }
        }
    }

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
