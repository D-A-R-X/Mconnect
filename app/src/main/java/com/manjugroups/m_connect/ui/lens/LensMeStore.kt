package com.manjugroups.m_connect.ui.lens

import android.content.Context
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.LensMeResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The signed-in staff member's own Lens state (GET /api/lens/me), shared by the
 * pinned Home task card, the App Library tile and the "My face enrollment"
 * screen. A 404 means the server doesn't have self-enrollment yet: every part
 * of the feature then stays hidden (never an error).
 */
object LensMeStore {

    data class State(
        /** Last good answer for [staffId]; null until one arrives. */
        val me: LensMeResponse? = null,
        val staffId: String? = null,
        val loading: Boolean = false,
        /** The server answered 404: not deployed. */
        val unsupported: Boolean = false,
        /** The last read failed (offline, server error) before any answer this launch. */
        val failed: Boolean = false,
    ) {
        val task: LensSelfRules.Task? get() = if (unsupported) null else LensSelfRules.task(me?.task)
        /** The server has answered for [staffId] this launch (a task, no task, or "not deployed"). */
        val answered: Boolean get() = me != null || unsupported
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var job: Job? = null
    private var lastLoadAt = 0L

    private const val PREFS = "lens_me"
    private const val KEY_SUPPORTED = "supported_"
    private const val KEY_TASK = "task_"
    private const val MIN_INTERVAL_MS = 60_000L

    /** True once /api/lens/me has answered for this staff member (feature deployed). */
    fun isSupported(context: Context, staffId: String?): Boolean {
        if (staffId.isNullOrBlank()) return false
        val s = _state.value
        if (s.staffId == staffId) {
            if (s.unsupported) return false
            if (s.me != null) return true
        }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SUPPORTED + staffId, false)
    }

    /**
     * The task the server last gave this staff member, kept on the phone so the
     * enrollment gate is up at once after closing and reopening the app.
     */
    fun cachedTask(context: Context, staffId: String?): LensSelfRules.Task? {
        if (staffId.isNullOrBlank()) return null
        return LensGatePolicy.decode(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TASK + staffId, null),
        )
    }

    /**
     * Loads /api/lens/me. [force] skips the 60-second throttle (after an
     * enrollment, retake or request). Safe to call from any screen; one request
     * runs at a time.
     */
    fun refresh(context: Context, token: String, staffId: String?, force: Boolean = false) {
        if (token.isBlank() || staffId.isNullOrBlank()) return
        val now = System.currentTimeMillis()
        val current = _state.value
        if (current.staffId != staffId) {
            // Another account signed in on this phone: never show the old one's state.
            job?.cancel()
            _state.value = State(staffId = staffId)
            lastLoadAt = 0L
        } else {
            if (job?.isActive == true) {
                if (!force) return
                // A refresh that started before an enrollment must not win over
                // the one asked for after it.
                job?.cancel()
            }
            if (!force && now - lastLoadAt < MIN_INTERVAL_MS && (current.me != null || current.unsupported)) return
        }
        val appContext = context.applicationContext
        _state.value = _state.value.copy(loading = true)
        job = scope.launch {
            try {
                val res = ApiService.create().getLensMe(token)
                val body = res.body()
                if (_state.value.staffId != staffId) return@launch
                lastLoadAt = System.currentTimeMillis()
                when {
                    res.isSuccessful && body != null && body.success != false -> {
                        _state.value = State(me = body, staffId = staffId, loading = false, unsupported = false)
                        remember(appContext, staffId, true)
                        rememberTask(appContext, staffId, LensSelfRules.task(body.task))
                    }
                    res.code() == 404 -> {
                        _state.value = State(staffId = staffId, loading = false, unsupported = true)
                        remember(appContext, staffId, false)
                        rememberTask(appContext, staffId, null)
                    }
                    // Any other failure: keep what we had (offline, busy, 5xx).
                    else -> _state.value = _state.value.copy(loading = false, failed = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_state.value.staffId == staffId) _state.value = _state.value.copy(loading = false, failed = true)
            }
        }
    }

    /** Sign-out: drop the cached state (the next account loads its own). */
    fun clear() {
        job?.cancel()
        _state.value = State()
        lastLoadAt = 0L
    }

    private fun rememberTask(context: Context, staffId: String, task: LensSelfRules.Task?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TASK + staffId, LensGatePolicy.encode(task)).apply()
    }

    private fun remember(context: Context, staffId: String, supported: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SUPPORTED + staffId, supported).apply()
    }
}
