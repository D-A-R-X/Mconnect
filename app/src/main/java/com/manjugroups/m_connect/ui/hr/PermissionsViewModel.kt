package com.manjugroups.m_connect.ui.hr

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manjugroups.m_connect.network.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PermissionsState(
    val usedHours: Double = 0.0,
    val limitHours: Double = 0.0,
    val count: Int = 0,
    val myPermissions: List<PermissionData> = emptyList(),
    // Team Permission scope — direct-report pending approvals.
    val pendingApprovals: List<PermissionData> = emptyList(),
    // All Permission scope — every request company-wide (admins / viewAll).
    val allApprovals: List<PermissionData> = emptyList(),
    val isApplying: Boolean = false,
    val isLoading: Boolean = false,
    val isTeamLoading: Boolean = false,
    val isAllLoading: Boolean = false,
    val usageLoaded: Boolean = false,
    // MMS-290: what's left this month; null = unknown (Apply stays open).
    val remainingHours: Double? = null,
    val remainingRequests: Int? = null,
)

class PermissionsViewModel(private val api: ApiService = ApiService.create(),
    private val currentPeriod: () -> String = { HrApplicationDates.todayIso().take(7) }) : ViewModel() {
    private val mine = HrPagedFeed<PermissionData> { it.id }
    private val review = HrPagedFeed<PermissionData> { it.id }
    private val all = HrPagedFeed<PermissionData> { it.id }

    private var loadJob: Job? = null
    private var loadKey: List<Any?>? = null
    private var loadGeneration = 0
    private var ownerEpoch = 0L
    private var refreshLoaded: (() -> Unit)? = null
    private val mutatingIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val _uiState = MutableStateFlow(PermissionsState())
    val uiState: StateFlow<PermissionsState> = _uiState.asStateFlow()

    private val _event = MutableSharedFlow<HrUiEvent>()
    val event: SharedFlow<HrUiEvent> = _event.asSharedFlow()

    fun load(
        bearerToken: String,
        canApprove: Boolean,
        fromDate: String? = null,
        toDate: String? = null,
        status: String? = null,
        staffId: String? = null,
        force: Boolean = false,
        selfStaffId: String? = null,
        canViewAll: Boolean = canApprove,
        effectiveAdmin: Boolean = false,
    ) {
        val period = currentPeriod()
        val key = listOf(bearerToken, canApprove, fromDate, toDate, status, staffId, selfStaffId, canViewAll, effectiveAdmin, period)
        if (!force && key == loadKey && loadJob?.isActive == true && _uiState.value.isLoading) return
        val generation = ++loadGeneration
        loadJob?.cancel()
        if (loadKey?.firstOrNull() != bearerToken || loadKey?.getOrNull(6) != selfStaffId) {
            ownerEpoch++
            _uiState.value = PermissionsState()
        }
        if (loadKey?.lastOrNull() != period) _uiState.value = _uiState.value.copy(
            usageLoaded = false, remainingHours = null, remainingRequests = null, usedHours = 0.0, count = 0)
        loadKey = key
        refreshLoaded = { load(bearerToken, canApprove, fromDate, toDate, status, staffId,
            force = true, selfStaffId = selfStaffId, canViewAll = canViewAll, effectiveAdmin = effectiveAdmin) }
        mine.configure { cursor ->
            val response = api.getMyPermissions(bearerToken, staffId = selfStaffId, fromDate = fromDate,
                toDate = toDate, status = status, cursor = cursor, pageSize = 100)
            HrReadPage(response.success, response.permissions, response.nextCursor, response.hasMore)
        }
        review.configure { cursor ->
            val response = api.getPendingPermissionApprovals(bearerToken, scope = "direct",
                fromDate = fromDate, toDate = toDate, status = status, staffId = staffId, cursor = cursor, pageSize = 100)
            HrReadPage(response.success, response.permissions, response.nextCursor, response.hasMore)
        }
        all.configure { cursor ->
            val response = api.getPendingPermissionApprovals(bearerToken, scope = "direct", all = true,
                fromDate = fromDate, toDate = toDate, status = status, staffId = staffId, cursor = cursor, pageSize = 100)
            HrReadPage(response.success, response.permissions, response.nextCursor, response.hasMore)
        }
        _uiState.value = _uiState.value.copy(isLoading = true, isTeamLoading = true, isAllLoading = canViewAll,
            allApprovals = if (canViewAll) _uiState.value.allApprovals else emptyList())
        loadJob = viewModelScope.launch {
            // Publish each dataset independently; a slow optional read must not
            // keep the selected list hidden or a refresh spinner running.
            launch {
                try {
                    val history = mine.loadNext()
                    if (generation == loadGeneration && history != null) {
                        _uiState.value = _uiState.value.copy(myPermissions = history)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (generation == loadGeneration) _event.emitOwned(HrApplicationError.message(error, "Permission")) { generation == loadGeneration }
                } finally {
                    if (generation == loadGeneration) _uiState.value = _uiState.value.copy(isLoading = false)
                }
            }
            launch {
                val usage = hrRead { api.getPermissionUsage(bearerToken) }
                if (generation == loadGeneration && currentPeriod() == period && usage?.success == true) {
                    _uiState.value = _uiState.value.copy(
                        usedHours = usage.usedHours ?: usage.totalHours ?: _uiState.value.usedHours,
                        limitHours = usage.limitHours ?: _uiState.value.limitHours,
                        count = usage.count ?: _uiState.value.count,
                        usageLoaded = true,
                        remainingHours = usage.remainingHours
                            ?: usage.limitHours?.let { limit ->
                                (limit - (usage.usedHours ?: usage.totalHours ?: 0.0)).coerceAtLeast(0.0)
                            },
                        remainingRequests = usage.remainingRequests
                            ?: usage.requestLimit?.let { limit -> (limit - (usage.count ?: 0)).coerceAtLeast(0) },
                    )
                }
            }
            launch {
                val policy = hrRead { api.getPolicy(bearerToken) }
                if (generation == loadGeneration && policy?.success == true && !_uiState.value.usageLoaded) {
                    policy?.policy?.permission?.monthlyLimitHours?.let {
                        _uiState.value = _uiState.value.copy(limitHours = it)
                    }
                }
            }
            // The Review endpoint also serves current assignees who do not
            // have the generic approve grant. It never grants All access.
            run {
                launch {
                    try {
                        val response = review.loadNext()
                        if (generation == loadGeneration && response != null) {
                            _uiState.value = _uiState.value.copy(pendingApprovals = response)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        if (generation == loadGeneration) _event.emitOwned(HrApplicationError.message(error, "Permission")) { generation == loadGeneration }
                    } finally {
                        if (generation == loadGeneration) _uiState.value = _uiState.value.copy(isTeamLoading = false)
                    }
                }
                if (canViewAll) launch {
                    try {
                        val response = all.loadNext()
                        if (generation == loadGeneration && response != null) {
                            _uiState.value = _uiState.value.copy(allApprovals = response)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        if (generation == loadGeneration) _event.emitOwned(HrApplicationError.message(error, "Permission")) { generation == loadGeneration }
                    } finally {
                        if (generation == loadGeneration) _uiState.value = _uiState.value.copy(isAllLoading = false)
                    }
                }
            }
        }
    }

    fun loadNextPage(scope: Int) {
        val key = loadKey ?: return
        if (scope == 2 && key[7] != true) return
        val generation = loadGeneration
        val feed = when (scope) { 1 -> review; 2 -> all; else -> mine }
        viewModelScope.launch {
            try {
                val rows = feed.loadNext() ?: return@launch
                if (generation != loadGeneration) return@launch
                _uiState.value = when (scope) {
                    1 -> _uiState.value.copy(pendingApprovals = rows)
                    2 -> _uiState.value.copy(allApprovals = rows)
                    else -> _uiState.value.copy(myPermissions = rows)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (generation == loadGeneration) _event.emitOwned(HrApplicationError.message(error, "Permission")) { generation == loadGeneration } }
        }
    }

    fun applyPermission(bearerToken: String, date: String, fromTime: String, toTime: String, reason: String, ownerIsCurrent: () -> Boolean) {
        val isCurrent = operationIsCurrent(bearerToken, ownerIsCurrent) ?: return
        if (_uiState.value.isApplying) return
        _uiState.value = _uiState.value.copy(isApplying = true)
        viewModelScope.launch {
            try {
                if (!isCurrent()) return@launch
                val resp = api.applyPermission(bearerToken, ApplyPermissionRequest(date, fromTime, toTime, reason))
                if (!isCurrent()) return@launch
                if (resp.success) {
                    _event.emitOwned("Permission applied successfully!", isCurrent)
                    if (isCurrent()) refreshLoaded?.invoke()
                } else {
                    _event.emitOwned(resp.error ?: "Failed to apply", isCurrent)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isCurrent()) _event.emitOwned(HrApplicationError.message(e, "Permission"), isCurrent)
            } finally {
                if (isCurrent()) _uiState.value = _uiState.value.copy(isApplying = false)
            }
        }
    }

    fun approvePermission(bearerToken: String, id: String, canApprove: Boolean, ownerIsCurrent: () -> Boolean) {
        val isCurrent = operationIsCurrent(bearerToken, ownerIsCurrent) ?: return
        if (!canMutate(bearerToken, id, cancel = false)) return
        if (!mutatingIds.add(id)) return
        viewModelScope.launch {
            try {
                if (!isCurrent() || !canMutate(bearerToken, id, cancel = false)) return@launch
                val resp = api.approvePermission(bearerToken, IdRequest(id))
                if (!isCurrent()) return@launch
                if (resp.success) {
                    _event.emitOwned("Permission decision saved", isCurrent)
                    if (isCurrent()) refreshLoaded?.invoke()
                } else {
                    _event.emitOwned(resp.error ?: "Failed to approve permission", isCurrent)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isCurrent()) _event.emitOwned(e.message ?: "Network error", isCurrent)
            } finally { mutatingIds.remove(id) }
        }
    }

    fun rejectPermission(bearerToken: String, id: String, reason: String, canApprove: Boolean, ownerIsCurrent: () -> Boolean) {
        val isCurrent = operationIsCurrent(bearerToken, ownerIsCurrent) ?: return
        if (!canMutate(bearerToken, id, cancel = false)) return
        if (!mutatingIds.add(id)) return
        viewModelScope.launch {
            try {
                if (!isCurrent() || !canMutate(bearerToken, id, cancel = false)) return@launch
                val resp = api.rejectPermission(bearerToken, RejectRequest(id, reason))
                if (!isCurrent()) return@launch
                if (resp.success) {
                    _event.emitOwned("Permission rejected", isCurrent)
                    if (isCurrent()) refreshLoaded?.invoke()
                } else {
                    _event.emitOwned(resp.error ?: "Failed to reject permission", isCurrent)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isCurrent()) _event.emitOwned(e.message ?: "Network error", isCurrent)
            } finally { mutatingIds.remove(id) }
        }
    }

    /**
     * Cancel one of the user's own pending permission requests. Hits
     * /api/hr/permissions/cancel with the row id; reloads on success
     * so the cancelled row disappears (or flips to a terminal state,
     * depending on backend semantics).
     */
    /** Cancels on their way; the row stays listed until the reload. */

    fun cancelPermission(bearerToken: String, id: String, canApprove: Boolean, ownerIsCurrent: () -> Boolean) {
        val isCurrent = operationIsCurrent(bearerToken, ownerIsCurrent) ?: return
        if (!canMutate(bearerToken, id, cancel = true)) return
        // A slow cancel (9 s seen) left the row on screen, the staff member
        // cancelled again, and the server refused the second: "Only pending
        // permissions can be cancelled". Send one per request.
        if (!mutatingIds.add(id)) return
        viewModelScope.launch {
            try {
                if (!isCurrent() || !canMutate(bearerToken, id, cancel = true)) return@launch
                val resp = api.cancelPermission(bearerToken, IdRequest(id))
                if (!isCurrent()) return@launch
                if (resp.success) {
                    _event.emitOwned("Permission request cancelled", isCurrent)
                    if (isCurrent()) refreshLoaded?.invoke()
                } else {
                    _event.emitOwned(resp.error ?: "Failed to cancel permission", isCurrent)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (isCurrent()) _event.emitOwned(e.message ?: "Network error", isCurrent)
            } finally {
                mutatingIds.remove(id)
            }
        }
    }

    /** Retain the original effective subject even when a session token is reused. */
    private fun operationIsCurrent(token: String, ownerIsCurrent: () -> Boolean): (() -> Boolean)? {
        val key = loadKey ?: return null
        val actor = key[6] as? String ?: return null
        val epoch = ownerEpoch
        if (key[0] != token || actor.isBlank() || !ownerIsCurrent()) return null
        return { ownerEpoch == epoch && loadKey?.getOrNull(0) == token &&
            loadKey?.getOrNull(6) == actor && ownerIsCurrent() }
    }

    private fun canMutate(token: String, id: String, cancel: Boolean): Boolean {
        val key = loadKey ?: return false
        if (key[0] != token) return false
        val actor = key[6] as? String
        val row = (_uiState.value.myPermissions + _uiState.value.pendingApprovals + _uiState.value.allApprovals)
            .firstOrNull { it.id == id } ?: return false
        return if (cancel) PermissionRowAccess.canCancel(row, actor)
        else PermissionRowAccess.canAct(row, actor, key[8] == true)
    }
}
