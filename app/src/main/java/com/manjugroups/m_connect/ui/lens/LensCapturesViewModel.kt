package com.manjugroups.m_connect.ui.lens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manjugroups.m_connect.network.ApiErrors
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.LensCaptureItem
import com.manjugroups.m_connect.network.LensDeleteRequest
import com.manjugroups.m_connect.network.LensEnrollmentInfo
import com.manjugroups.m_connect.network.LensPendingRequest
import com.manjugroups.m_connect.network.LensReenrollGrant
import com.manjugroups.m_connect.network.LensReenrollGrantBody
import com.manjugroups.m_connect.network.LensReenrollGrantItem
import com.manjugroups.m_connect.network.LensReenrollRequestBody
import com.manjugroups.m_connect.network.LensReenrollRequestInfo
import com.manjugroups.m_connect.network.LensReenrollRevokeBody
import com.manjugroups.m_connect.network.LensRequestIdBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import retrofit2.Response

data class LensCapturesUiState(
    val loading: Boolean = true,
    val loaded: Boolean = false,
    val captures: List<LensCaptureItem> = emptyList(),
    val enrollment: LensEnrollmentInfo? = null,
    val error: String? = null,
    /** "send", "all", "grant", "revoke", "request", "cancel" or a captureId while that action runs. */
    val busy: String? = null,
    /** Open re-enroll for this staff member, and their latest request. */
    val grant: LensReenrollGrant? = null,
    val request: LensReenrollRequestInfo? = null,
    /** Self mode only: the server's task for the signed-in staff member. */
    val task: LensSelfRules.Task? = null,
    /** Self mode: /api/lens/me isn't deployed (feature hidden). */
    val unsupported: Boolean = false,
) {
    /** Newest live photo of each pose (the server lists newest first). */
    fun photoFor(pose: LensPose): LensCaptureItem? = captures.firstOrNull { it.pose == pose.key }
    val waiting: Int get() = captures.count { it.lensStatus != "enrolled" }
}

/**
 * A staff member's saved Lens photos. Manager mode (staff list → a person):
 * Send to Lens, retake, delete, and enable / turn off re-enroll. Self mode
 * ("My face enrollment"): the signed-in staff member's own photos from
 * /api/lens/me, enroll / re-enroll only as the server allows, and requests.
 */
class LensCapturesViewModel : ViewModel() {

    private val api = ApiService.create()
    private val _state = MutableStateFlow(LensCapturesUiState())
    val state: StateFlow<LensCapturesUiState> = _state.asStateFlow()

    fun load(token: String, staffId: String, silent: Boolean = false, self: Boolean = false) {
        if (!silent) _state.update { it.copy(loading = !it.loaded, error = null) }
        viewModelScope.launch {
            if (self) loadSelf(token) else loadStaff(token, staffId)
        }
    }

    private suspend fun loadStaff(token: String, staffId: String) {
        try {
            val res = LensBusyRetry.response { api.getLensCaptures(token, staffId) }
            val body = res.body()
            if (res.isSuccessful && body != null && body.success != false) {
                _state.update {
                    it.copy(
                        loading = false,
                        loaded = true,
                        captures = body.captures.orEmpty().filter { c -> !c.captureId.isNullOrBlank() },
                        enrollment = body.enrollment,
                        grant = body.reenroll,
                        request = body.reenrollRequest,
                        error = null,
                    )
                }
            } else {
                val message = LensErrors.parse(res.code(), runCatching { res.errorBody()?.string() }.getOrNull()).message
                _state.update { it.copy(loading = false, error = message) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(loading = false, error = ApiErrors.noticeFor(e, "Couldn't load the photos.").text) }
        }
    }

    private suspend fun loadSelf(token: String) {
        try {
            val res = LensBusyRetry.response { api.getLensMe(token) }
            val body = res.body()
            if (res.isSuccessful && body != null && body.success != false) {
                _state.update {
                    it.copy(
                        loading = false,
                        loaded = true,
                        captures = body.captures.orEmpty().filter { c -> !c.captureId.isNullOrBlank() },
                        enrollment = body.enrollment,
                        grant = body.reenroll,
                        request = body.request,
                        task = LensSelfRules.task(body.task),
                        unsupported = false,
                        error = null,
                    )
                }
            } else if (res.code() == 404) {
                _state.update { it.copy(loading = false, unsupported = true, error = LensErrors.NOT_DEPLOYED_MESSAGE) }
            } else {
                val message = LensErrors.parse(res.code(), runCatching { res.errorBody()?.string() }.getOrNull()).message
                _state.update { it.copy(loading = false, error = message) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(loading = false, error = ApiErrors.noticeFor(e, "Couldn't load your photos.").text) }
        }
    }

    /** Sends the waiting photos to Lens (no re-recording). [onDone] gets (success, message). */
    fun sendPending(token: String, staffId: String, onDone: (Boolean, String) -> Unit) {
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = "send") }
        viewModelScope.launch {
            val (ok, message) = try {
                val res = api.sendPendingLensPhotos(token, LensPendingRequest(staffId))
                val body = res.body()
                if (res.isSuccessful && body?.success != false) {
                    val notUsed = body?.failed.orEmpty().size
                    true to buildString {
                        append("Sent to Lens: ${body?.addedSamples ?: 0} added, ${body?.faceSamples ?: 0} photos for the cameras.")
                        if (notUsed > 0) append(" $notUsed not used.")
                    }
                } else {
                    false to errorOf(res)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't send the photos to Lens.").text
            }
            _state.update { it.copy(busy = null) }
            onDone(ok, message)
            load(token, staffId, silent = true)
        }
    }

    /** Deletes one saved photo ([captureId]) or all of them (null). Never touches Lens. */
    fun delete(token: String, staffId: String, captureId: String?, onDone: (Boolean, String) -> Unit) {
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = captureId ?: "all") }
        viewModelScope.launch {
            val (ok, message) = try {
                val request = if (captureId != null) LensDeleteRequest(captureId = captureId)
                else LensDeleteRequest(staffId = staffId, all = true)
                val res = api.deleteLensCaptures(token, request)
                val body = res.body()
                if (res.isSuccessful && body?.success != false) {
                    val n = body?.deleted ?: 0
                    true to if (n == 1) "Photo deleted." else "$n photos deleted."
                } else {
                    false to errorOf(res)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't delete the photo.").text
            }
            _state.update { it.copy(busy = null) }
            onDone(ok, message)
            load(token, staffId, silent = true)
        }
    }

    /** Manager: enable re-enroll for this staff member (every photo, or [poses]). */
    fun grant(token: String, staffId: String, all: Boolean, poses: Collection<LensPose>, onDone: (Boolean, String) -> Unit) {
        if (_state.value.busy != null) return
        if (!all && poses.isEmpty()) return
        _state.update { it.copy(busy = "grant") }
        viewModelScope.launch {
            val (ok, message) = try {
                val item = LensReenrollGrantItem(staffId = staffId, all = all, poses = if (all) emptyList() else poses.map { it.key })
                val res = api.grantLensReenroll(token, LensReenrollGrantBody(items = listOf(item)))
                val body = res.body()
                if (res.isSuccessful && body?.success != false) {
                    val skipped = body?.skipped.orEmpty().firstOrNull()
                    if ((body?.granted ?: 1) == 0 && skipped != null) {
                        false to LensErrors.parse(400, """{"code":"${skipped.reason.orEmpty()}"}""").message
                    } else {
                        true to "Re-enroll enabled. They'll see it on their Home screen."
                    }
                } else {
                    false to errorOf(res)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't enable re-enroll.").text
            }
            _state.update { it.copy(busy = null) }
            onDone(ok, message)
            load(token, staffId, silent = true)
        }
    }

    /** Manager: turn this staff member's open re-enroll off. */
    fun revoke(token: String, staffId: String, onDone: (Boolean, String) -> Unit) {
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = "revoke") }
        viewModelScope.launch {
            val (ok, message) = try {
                val res = api.revokeLensReenroll(token, LensReenrollRevokeBody(listOf(staffId)))
                if (res.isSuccessful && res.body()?.success != false) true to "Re-enroll turned off."
                else false to errorOf(res)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't turn re-enroll off.").text
            }
            _state.update { it.copy(busy = null) }
            onDone(ok, message)
            load(token, staffId, silent = true)
        }
    }

    /** Self: ask a manager to enable re-enroll. */
    fun request(token: String, all: Boolean, poses: Collection<LensPose>, reason: String?, onDone: (Boolean, String) -> Unit) {
        if (_state.value.busy != null) return
        LensSelfRules.validateRequest(all, poses, reason)?.let { onDone(false, it); return }
        _state.update { it.copy(busy = "request") }
        viewModelScope.launch {
            val (ok, message) = try {
                val body = LensReenrollRequestBody(
                    all = all,
                    poses = if (all) emptyList() else poses.map { it.key },
                    reason = LensSelfRules.cleanReason(reason),
                )
                val res = api.requestLensReenroll(token, body)
                if (res.isSuccessful && res.body()?.success != false) true to "Request sent. You'll be told when it's approved."
                else false to errorOf(res)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't send the request.").text
            }
            _state.update { it.copy(busy = null) }
            onDone(ok, message)
            load(token, staffId = "", silent = true, self = true)
        }
    }

    /** Self: withdraw the pending request. */
    fun cancelRequest(token: String, onDone: (Boolean, String) -> Unit) {
        val requestId = _state.value.request?.requestId ?: return
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = "cancel") }
        viewModelScope.launch {
            val (ok, message) = try {
                val res = api.cancelLensReenrollRequest(token, LensRequestIdBody(requestId))
                if (res.isSuccessful && res.body()?.success != false) true to "Request cancelled."
                else false to errorOf(res)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't cancel the request.").text
            }
            _state.update { it.copy(busy = null) }
            onDone(ok, message)
            load(token, staffId = "", silent = true, self = true)
        }
    }

    private fun errorOf(res: Response<*>): String =
        LensErrors.parse(res.code(), runCatching { res.errorBody()?.string() }.getOrNull()).message
}
