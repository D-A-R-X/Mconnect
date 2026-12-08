package com.manjugroups.m_connect.ui.lens

import android.animation.ObjectAnimator
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import coil.load
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.fragment.app.viewModels
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentLensRequestsBinding
import com.manjugroups.m_connect.databinding.ItemLensRequestBinding
import com.manjugroups.m_connect.network.ApiErrors
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.LensReenrollDecideBody
import com.manjugroups.m_connect.network.LensCaptureItem
import com.manjugroups.m_connect.network.LensReenrollQueueItem
import com.manjugroups.m_connect.ui.common.AppBottomSheets
import com.manjugroups.m_connect.ui.common.Floater
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LensRequestsUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val items: List<LensReenrollQueueItem> = emptyList(),
    val error: String? = null,
    /** requestId being approved / rejected. */
    val busy: String? = null,
    /** Each requesting person's saved photos (staffId -> photos), loaded as rows appear. */
    val photos: Map<String, List<LensCaptureItem>> = emptyMap(),
)

/** Managers' re-enroll request queue: load, approve, reject. */
class LensRequestsViewModel : ViewModel() {
    private val api = ApiService.create()
    private val photoRequested = mutableSetOf<String>()
    private val _state = MutableStateFlow(LensRequestsUiState())
    val state: StateFlow<LensRequestsUiState> = _state.asStateFlow()

    fun load(token: String, refresh: Boolean = false) {
        _state.update { it.copy(loading = !refresh && it.items.isEmpty(), refreshing = refresh, error = null) }
        viewModelScope.launch {
            try {
                val res = LensBusyRetry.response { api.getLensReenrollRequests(token) }
                val body = res.body()
                if (res.isSuccessful && body != null && body.success != false) {
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            items = body.items.orEmpty().filter { r -> !r.requestId.isNullOrBlank() },
                        )
                    }
                } else {
                    val message = LensErrors.parse(res.code(), runCatching { res.errorBody()?.string() }.getOrNull()).message
                    _state.update { it.copy(loading = false, refreshing = false, error = message) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, refreshing = false, error = ApiErrors.noticeFor(e, "Couldn't load the requests.").text) }
            }
        }
    }

    /** The approver sees what the person is asking to redo: load their saved photos once. */
    fun loadPhotos(token: String, staffId: String) {
        if (staffId.isBlank() || !photoRequested.add(staffId)) return
        viewModelScope.launch {
            try {
                val res = LensBusyRetry.response { api.getLensCaptures(token, staffId) }
                val captures = res.body()?.captures.orEmpty().filter { !it.captureId.isNullOrBlank() && !it.url.isNullOrBlank() }
                if (res.isSuccessful) _state.update { it.copy(photos = it.photos + (staffId to captures)) }
                else photoRequested.remove(staffId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                photoRequested.remove(staffId) // retried when the row shows again
            }
        }
    }

    fun decide(token: String, requestId: String, approve: Boolean, note: String?, onDone: (Boolean, String) -> Unit) {
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = requestId) }
        viewModelScope.launch {
            val (ok, message) = try {
                val res = api.decideLensReenrollRequest(token, LensReenrollDecideBody(requestId, approve, note?.trim()?.takeIf { it.isNotEmpty() }))
                if (res.isSuccessful && res.body()?.success != false) {
                    true to if (approve) "Approved. They'll see Re-enroll on their Home screen." else "Request rejected."
                } else {
                    false to LensErrors.parse(res.code(), runCatching { res.errorBody()?.string() }.getOrNull()).message
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't save the decision.").text
            }
            _state.update { s ->
                s.copy(busy = null, items = if (ok) s.items.filter { it.requestId != requestId } else s.items)
            }
            onDone(ok, message)
        }
    }
}

/** HR > Lens Enrollment > Requests (managers only). */
class LensReenrollRequestsFragment : Fragment() {

    private var _binding: FragmentLensRequestsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: LensRequestsViewModel by viewModels()
    private lateinit var session: SessionManager
    private var skeletonAnim: ObjectAnimator? = null
    private val adapter = RequestAdapter(
        onDecide = ::onDecide,
        onNeedPhotos = { staffId -> viewModel.loadPhotos(session.bearerToken, staffId) },
        onOpenPhoto = ::showPhoto,
    )

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentLensRequestsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onResume() {
        super.onResume()
        (activity as? com.manjugroups.m_connect.MainActivity)
            ?.setTopBarAppearance(android.graphics.Color.WHITE, true, fullBleed = true)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        session = SessionManager(requireContext())
        if (!LensAccess.canManageReenroll(requireContext(), session)) {
            parentFragmentManager.popBackStack()
            return
        }
        com.manjugroups.m_connect.ui.common.StatusBarInsets.padHeader(binding.lensRequestsHeader, fixedHeight = true)
        binding.rvLensRequests.layoutManager = LinearLayoutManager(requireContext())
        binding.rvLensRequests.adapter = adapter
        binding.lensRequestsSwipe.setOnRefreshListener { viewModel.load(session.bearerToken, refresh = true) }
        if (viewModel.state.value.items.isEmpty()) viewModel.load(session.bearerToken)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::render)
            }
        }
    }

    private fun render(state: LensRequestsUiState) {
        val b = _binding ?: return
        if (state.loading) {
            b.lensRequestsSkeletonScroll.isVisible = true
            if (skeletonAnim == null) skeletonAnim = SkeletonLoader.show(b.lensRequestsSkeleton, count = 4)
        } else {
            skeletonAnim?.cancel()
            skeletonAnim = null
            b.lensRequestsSkeleton.removeAllViews()
            b.lensRequestsSkeletonScroll.isVisible = false
        }
        b.lensRequestsSwipe.isRefreshing = state.refreshing
        adapter.busyId = state.busy
        adapter.photos = state.photos
        adapter.submitList(state.items)
        adapter.notifyItemRangeChanged(0, adapter.itemCount)
        val empty = !state.loading && state.items.isEmpty()
        b.tvLensRequestsEmpty.isVisible = empty
        b.tvLensRequestsEmpty.text = state.error ?: getString(R.string.lens_requests_empty)
    }

    private fun onDecide(item: LensReenrollQueueItem, approve: Boolean) {
        val id = item.requestId ?: return
        val done: (Boolean, String) -> Unit = { ok, msg ->
            if (ok) {
                Floater.success(msg)
                setFragmentResult(RESULT_KEY, Bundle())
            } else {
                Floater.warning(msg)
            }
        }
        if (approve) {
            viewModel.decide(session.bearerToken, id, approve = true, note = null, onDone = done)
        } else {
            AppBottomSheets.showTextInput(
                ctx = requireContext(),
                title = getString(R.string.lens_reject),
                fields = listOf(getString(R.string.lens_reject_note_hint) to null),
                saveLabel = getString(R.string.lens_reject),
            ) { values ->
                viewModel.decide(session.bearerToken, id, approve = false, note = values.firstOrNull(), onDone = done)
            }
        }
    }

    /** One saved photo, large, so the approver can look at it properly. Tap to close. */
    private fun showPhoto(url: String, label: String) {
        val ctx = requireContext()
        val dialog = android.app.Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val frame = android.widget.FrameLayout(ctx).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val image = android.widget.ImageView(ctx).apply { scaleType = android.widget.ImageView.ScaleType.FIT_CENTER }
        frame.addView(image, android.widget.FrameLayout.LayoutParams(-1, -1))
        frame.addView(
            android.widget.TextView(ctx).apply {
                text = label
                setTextColor(android.graphics.Color.WHITE)
                textSize = 15f
                setPadding(48, 96, 48, 24)
            },
            android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.START),
        )
        image.load(url)
        frame.setOnClickListener { dialog.dismiss() }
        dialog.setContentView(frame)
        dialog.show()
    }

    override fun onDestroyView() {
        skeletonAnim?.cancel()
        skeletonAnim = null
        _binding?.rvLensRequests?.adapter = null
        _binding = null
        super.onDestroyView()
    }

    private class RequestAdapter(
        private val onDecide: (LensReenrollQueueItem, Boolean) -> Unit,
        private val onNeedPhotos: (String) -> Unit,
        private val onOpenPhoto: (String, String) -> Unit,
    ) : ListAdapter<LensReenrollQueueItem, RequestAdapter.Holder>(Diff) {

        var busyId: String? = null
        var photos: Map<String, List<LensCaptureItem>> = emptyMap()

        class Holder(val b: ItemLensRequestBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemLensRequestBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = getItem(position)
            val b = holder.b
            b.tvLensReqName.text = item.name?.trim().takeUnless { it.isNullOrEmpty() } ?: "Unnamed staff"
            val date = item.requestedAt?.takeIf { it > 0 }?.let {
                SimpleDateFormat("d MMM, h:mm a", Locale.getDefault()).format(Date(it.toLong()))
            }
            b.tvLensReqMeta.text = listOfNotNull(
                item.employeeCode?.takeIf { it.isNotBlank() },
                item.department?.takeIf { it.isNotBlank() },
                date,
            ).joinToString("  ·  ")
            b.tvLensReqScope.text = LensSelfRules.scopeLabel(item.all, item.poses)
            val reason = item.reason?.trim().orEmpty()
            b.tvLensReqReason.isVisible = reason.isNotEmpty()
            b.tvLensReqReason.text = "“$reason”"
            val busy = busyId != null
            b.btnLensReqApprove.isEnabled = !busy
            b.btnLensReqReject.isEnabled = !busy
            b.btnLensReqApprove.text = if (busyId == item.requestId) "…" else b.root.context.getString(R.string.lens_approve)
            bindPhotos(b, item)
            b.btnLensReqApprove.setOnClickListener { onDecide(item, true) }
            b.btnLensReqReject.setOnClickListener { onDecide(item, false) }
        }

        private fun attrColor(ctx: android.content.Context, attr: Int): Int {
            val tv = android.util.TypedValue()
            ctx.theme.resolveAttribute(attr, tv, true)
            return tv.data
        }

        /** The person's saved photos, the ones they want to redo marked, so the approver can judge. */
        private fun bindPhotos(b: ItemLensRequestBinding, item: LensReenrollQueueItem) {
            val staffId = item.staffId.orEmpty()
            val row = b.lensReqPhotoRow
            val ctx = b.root.context
            val saved = photos[staffId]
            if (saved == null) {
                b.lensReqPhotoScroll.isVisible = false
                b.tvLensReqNoPhotos.isVisible = false
                onNeedPhotos(staffId)
                return
            }
            row.removeAllViews()
            val asked = LensSelfRules.highlightedPoses(item.all, item.poses)
            val ordered = LensPose.guidedOrder.mapNotNull { pose -> saved.firstOrNull { it.pose == pose.key }?.let { pose to it } }
            b.lensReqPhotoScroll.isVisible = ordered.isNotEmpty()
            b.tvLensReqNoPhotos.isVisible = ordered.isEmpty()
            val dp = ctx.resources.displayMetrics.density
            ordered.forEach { (pose, capture) ->
                val cell = android.widget.LinearLayout(ctx).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                    alpha = if (pose in asked) 1f else 0.55f
                }
                val marked = pose in asked && item.all != true
                val image = android.widget.ImageView(ctx).apply {
                    scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    setBackgroundResource(R.drawable.bg_lens_thumb)
                    if (marked) {
                        // Warning-colour outline: the photos this person wants to redo.
                        foreground = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = 8 * dp
                            setStroke((2 * dp).toInt(), attrColor(ctx, R.attr.colorWarning))
                            setColor(android.graphics.Color.TRANSPARENT)
                        }
                    }
                    load(capture.url)
                    setOnClickListener { onOpenPhoto(capture.url.orEmpty(), pose.label) }
                }
                cell.addView(image, android.widget.LinearLayout.LayoutParams((64 * dp).toInt(), (80 * dp).toInt()))
                cell.addView(
                    android.widget.TextView(ctx).apply {
                        text = pose.label
                        textSize = 10f
                        setTextColor(attrColor(ctx, if (marked) R.attr.colorWarning else R.attr.colorForegroundSecondary))
                        gravity = android.view.Gravity.CENTER
                    },
                    android.widget.LinearLayout.LayoutParams((64 * dp).toInt(), android.widget.LinearLayout.LayoutParams.WRAP_CONTENT),
                )
                row.addView(cell, android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (8 * dp).toInt() })
            }
        }

        object Diff : DiffUtil.ItemCallback<LensReenrollQueueItem>() {
            override fun areItemsTheSame(oldItem: LensReenrollQueueItem, newItem: LensReenrollQueueItem) =
                oldItem.requestId == newItem.requestId
            override fun areContentsTheSame(oldItem: LensReenrollQueueItem, newItem: LensReenrollQueueItem) = oldItem == newItem
        }
    }

    companion object {
        /** Sent to the staff list after a decision (badges + count change). */
        const val RESULT_KEY = "lens_requests_changed"
    }
}
