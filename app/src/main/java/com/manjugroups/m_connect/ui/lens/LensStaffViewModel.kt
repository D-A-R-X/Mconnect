package com.manjugroups.m_connect.ui.lens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manjugroups.m_connect.network.ApiErrors
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.LensStaffItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.manjugroups.m_connect.network.LensReenrollGrantBody
import com.manjugroups.m_connect.network.LensReenrollGrantItem
import com.manjugroups.m_connect.network.LensReenrollRevokeBody

data class LensStaffUiState(
    val query: String = "",
    val items: List<LensStaffItem> = emptyList(),
    /** First page of the current query is loading (skeleton). */
    val loading: Boolean = true,
    /** Pull-to-refresh in progress (keep the list visible). */
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val nextCursor: String? = null,
    /** First-page failure with nothing to show. */
    val error: String? = null,
    /** Bumped on every completed first-page load so the list scrolls to top. */
    val generation: Int = 0,
    /** Re-enroll requests waiting for a manager (null on servers without it). */
    val pendingRequestCount: Int? = null,
    /** A bulk re-enroll action is running. */
    val bulkBusy: Boolean = false,
)

/** Lens Enrollment staff directory: search, cursor paging, refresh. */
class LensStaffViewModel : ViewModel() {

    private val api = ApiService.create()
    private val _state = MutableStateFlow(LensStaffUiState())
    val state: StateFlow<LensStaffUiState> = _state.asStateFlow()

    private var token: String = ""
    private var firstPageJob: Job? = null
    private var moreJob: Job? = null
    private var started = false

    fun start(bearerToken: String) {
        token = bearerToken
        if (started) return
        started = true
        loadFirstPage(debounceMs = 0, asRefresh = false)
    }

    fun onQueryChanged(query: String) {
        val q = query.trim()
        if (q == _state.value.query) return
        _state.update { it.copy(query = q) }
        loadFirstPage(debounceMs = 350, asRefresh = false)
    }

    fun refresh() = loadFirstPage(debounceMs = 0, asRefresh = true)

    /** Re-reads the list after an enrollment so the badge updates. */
    fun reloadQuietly() = loadFirstPage(debounceMs = 0, asRefresh = true, silent = true)


    fun loadMore() {
        val s = _state.value
        val cursor = s.nextCursor ?: return
        if (s.loading || s.loadingMore || moreJob?.isActive == true) return
        _state.update { it.copy(loadingMore = true) }
        val query = s.query
        moreJob = viewModelScope.launch {
            try {
                val page = LensBusyRetry.call { api.getLensStaff(token, query.ifBlank { null }, cursor) }
                if (_state.value.query != query) return@launch
                val seen = _state.value.items.mapNotNull { it.staffId }.toHashSet()
                val fresh = page.items.orEmpty().filter { it.staffId != null && seen.add(it.staffId) }
                _state.update {
                    it.copy(items = it.items + fresh, nextCursor = page.nextCursor, loadingMore = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep what's shown; scrolling again retries this page.
                _state.update { it.copy(loadingMore = false) }
            }
        }
    }

    /** Managers: enable re-enroll (all photos) for every ticked staff member. */
    fun bulkGrant(staffIds: List<String>, onDone: (Boolean, String) -> Unit) {
        if (staffIds.isEmpty() || _state.value.bulkBusy) return
        _state.update { it.copy(bulkBusy = true) }
        viewModelScope.launch {
            val (ok, message) = try {
                val body = LensReenrollGrantBody(items = staffIds.map { LensReenrollGrantItem(staffId = it, all = true) })
                val res = api.grantLensReenroll(token, body)
                val r = res.body()
                if (res.isSuccessful && r?.success != false) {
                    val granted = r?.granted ?: staffIds.size
                    val skipped = r?.skipped.orEmpty().size
                    true to buildString {
                        append("Re-enroll enabled for $granted staff.")
                        if (skipped > 0) append(" $skipped skipped (no employee code or inactive).")
                    }
                } else {
                    false to LensErrors.parse(res.code(), runCatching { res.errorBody()?.string() }.getOrNull()).message
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't enable re-enroll.").text
            }
            _state.update { it.copy(bulkBusy = false) }
            onDone(ok, message)
            if (ok) reloadQuietly()
        }
    }

    /** Managers: turn re-enroll off for every ticked staff member. */
    fun bulkRevoke(staffIds: List<String>, onDone: (Boolean, String) -> Unit) {
        if (staffIds.isEmpty() || _state.value.bulkBusy) return
        _state.update { it.copy(bulkBusy = true) }
        viewModelScope.launch {
            val (ok, message) = try {
                val res = api.revokeLensReenroll(token, LensReenrollRevokeBody(staffIds))
                val r = res.body()
                if (res.isSuccessful && r?.success != false) true to "Re-enroll turned off for ${r?.revoked ?: staffIds.size} staff."
                else false to LensErrors.parse(res.code(), runCatching { res.errorBody()?.string() }.getOrNull()).message
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't turn re-enroll off.").text
            }
            _state.update { it.copy(bulkBusy = false) }
            onDone(ok, message)
            if (ok) reloadQuietly()
        }
    }

    private fun loadFirstPage(debounceMs: Long, asRefresh: Boolean, silent: Boolean = false) {
        firstPageJob?.cancel()
        moreJob?.cancel()
        val query = _state.value.query
        _state.update {
            it.copy(
                loading = !asRefresh,
                refreshing = asRefresh && !silent,
                loadingMore = false,
                error = null,
            )
        }
        firstPageJob = viewModelScope.launch {
            if (debounceMs > 0) delay(debounceMs)
            try {
                val page = LensBusyRetry.call { api.getLensStaff(token, query.ifBlank { null }, null) }
                if (_state.value.query != query) return@launch
                val items = page.items.orEmpty().filter { !it.staffId.isNullOrBlank() }.distinctBy { it.staffId }
                _state.update {
                    it.copy(
                        items = items,
                        nextCursor = page.nextCursor,
                        loading = false,
                        refreshing = false,
                        error = null,
                        generation = it.generation + 1,
                        pendingRequestCount = page.pendingRequestCount,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val text = if ((e as? retrofit2.HttpException)?.code() == 404) {
                    // The route itself is missing: the server hasn't been deployed with Lens yet.
                    LensErrors.NOT_DEPLOYED_MESSAGE
                } else {
                    ApiErrors.noticeFor(e, "Couldn't load staff.").text
                }
                _state.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        // Keep a loaded list on a failed refresh; only an empty
                        // screen turns into the error state.
                        error = if (it.items.isEmpty()) text else null,
                    )
                }
                if (_state.value.items.isNotEmpty() && !silent) {
                    com.manjugroups.m_connect.ui.common.Floater.error(text)
                }
            }
        }
    }
}
