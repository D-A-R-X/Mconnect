package com.manjugroups.m_connect.ui.lens

import android.animation.ObjectAnimator
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResultListener
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import coil.transform.CircleCropTransformation
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentLensStaffBinding
import com.manjugroups.m_connect.databinding.ItemLensStaffBinding
import com.manjugroups.m_connect.network.LensStaffItem
import com.manjugroups.m_connect.ui.common.ProfilePhotos
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import com.manjugroups.m_connect.ui.common.pushDetail
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * HR > Lens Enrollment: the staff directory. Tapping a staff member opens the
 * guided face capture ([LensEnrollFragment]).
 */
class LensStaffFragment : Fragment() {

    private var _binding: FragmentLensStaffBinding? = null
    private val binding get() = _binding!!
    private val viewModel: LensStaffViewModel by viewModels()
    private lateinit var session: SessionManager
    private val adapter = StaffAdapter(::onRowClick)
    /** Managers on a server with re-enroll: Requests + Select mode. */
    private var manageReenroll = false
    private var skeletonAnim: ObjectAnimator? = null
    private var lastGeneration = -1

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentLensStaffBinding.inflate(inflater, container, false)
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
        if (!LensAccess.canSeeStaffList(requireContext(), session)) {
            // Lost the permission since the tile was shown: leave quietly.
            parentFragmentManager.popBackStack()
            return
        }
        // Full-bleed like the other detail screens: the header pads itself by
        // the status-bar inset instead of sliding under the status bar.
        com.manjugroups.m_connect.ui.common.StatusBarInsets.padHeader(binding.lensStaffHeader, fixedHeight = true)

        val layoutManager = LinearLayoutManager(requireContext())
        binding.rvLensStaff.layoutManager = layoutManager
        binding.rvLensStaff.adapter = adapter
        binding.rvLensStaff.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                if (layoutManager.findLastVisibleItemPosition() >= adapter.itemCount - 6) viewModel.loadMore()
            }
        })
        manageReenroll = LensAccess.canManageReenroll(requireContext(), session)
        binding.btnLensSelect.isVisible = manageReenroll
        binding.btnLensRequests.isVisible = manageReenroll
        binding.btnLensSelect.setOnClickListener { setSelecting(!adapter.selecting) }
        binding.btnLensRequests.setOnClickListener {
            dismissSearchKeyboard()
            parentFragmentManager.pushDetail(LensReenrollRequestsFragment())
        }
        binding.btnLensBulkEnable.setOnClickListener { confirmBulk(enable = true) }
        binding.btnLensBulkOff.setOnClickListener { confirmBulk(enable = false) }
        setFragmentResultListener(LensReenrollRequestsFragment.RESULT_KEY) { _, _ -> viewModel.reloadQuietly() }

        binding.lensSwipe.setOnRefreshListener { viewModel.refresh() }
        binding.btnLensRetry.setOnClickListener { viewModel.refresh() }
        binding.btnLensClearSearch.setOnClickListener { binding.etLensSearch.setText("") }
        binding.etLensSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                binding.btnLensClearSearch.isVisible = text.isNotEmpty()
                viewModel.onQueryChanged(text)
            }
        })

        // An enrollment finished, or saved photos changed: refresh the badges without a skeleton.
        setFragmentResultListener(LensEnrollFragment.RESULT_KEY) { _, _ -> viewModel.reloadQuietly() }
        setFragmentResultListener(LensCapturesFragment.RESULT_KEY) { _, _ -> viewModel.reloadQuietly() }

        viewModel.start(session.bearerToken)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::render)
            }
        }
    }

    private fun render(state: LensStaffUiState) {
        val b = _binding ?: return
        // Skeleton only while the first page of a query has nothing to show.
        if (state.loading) {
            b.lensSkeletonScroll.isVisible = true
            if (skeletonAnim == null) skeletonAnim = SkeletonLoader.show(b.lensSkeleton, count = 7)
        } else {
            skeletonAnim?.cancel()
            skeletonAnim = null
            b.lensSkeleton.alpha = 1f
            b.lensSkeleton.removeAllViews()
            b.lensSkeletonScroll.isVisible = false
        }
        b.lensSwipe.isRefreshing = state.refreshing

        val scrollTop = state.generation != lastGeneration
        lastGeneration = state.generation
        adapter.submitList(state.items) {
            if (scrollTop && _binding != null) b.rvLensStaff.scrollToPosition(0)
        }

        if (manageReenroll) {
            val pending = state.pendingRequestCount ?: 0
            b.btnLensRequests.text = if (pending > 0) getString(R.string.lens_requests_button_count, pending)
            else getString(R.string.lens_requests_button)
            renderBulkBar(state)
        }

        val showEmpty = !state.loading && state.items.isEmpty()
        b.lensEmpty.isVisible = showEmpty
        if (showEmpty) {
            b.tvLensEmpty.text = when {
                state.error != null -> state.error
                state.query.isNotBlank() -> getString(R.string.lens_empty_search, state.query)
                else -> getString(R.string.lens_empty_all)
            }
            b.btnLensRetry.isVisible = state.error != null
        }
    }

    private fun onRowClick(item: LensStaffItem) {
        if (adapter.selecting) {
            val id = item.staffId ?: return
            adapter.toggle(id)
            renderBulkBar(viewModel.state.value)
            return
        }
        openEnroll(item)
    }

    private fun setSelecting(on: Boolean) {
        val b = _binding ?: return
        adapter.setSelecting(on)
        b.btnLensSelect.text = getString(if (on) R.string.lens_select_cancel else R.string.lens_select)
        renderBulkBar(viewModel.state.value)
    }

    private fun renderBulkBar(state: LensStaffUiState) {
        val b = _binding ?: return
        val on = adapter.selecting
        b.lensBulkBar.isVisible = on
        if (!on) return
        val n = adapter.selectedIds.size
        b.tvLensBulkCount.text = getString(R.string.lens_bulk_selected, n)
        b.btnLensBulkEnable.isEnabled = n > 0 && !state.bulkBusy
        b.btnLensBulkOff.isEnabled = n > 0 && !state.bulkBusy
    }

    private fun confirmBulk(enable: Boolean) {
        val ids = adapter.selectedIds.toList()
        if (ids.isEmpty()) return
        com.manjugroups.m_connect.ui.common.AppBottomSheets.showConfirm(
            ctx = requireContext(),
            title = getString(if (enable) R.string.lens_bulk_confirm_title else R.string.lens_bulk_off_title),
            message = getString(if (enable) R.string.lens_bulk_confirm_body else R.string.lens_bulk_off_body, ids.size),
            confirmLabel = getString(if (enable) R.string.lens_bulk_enable else R.string.lens_bulk_turn_off),
            destructive = false,
        ) {
            val done: (Boolean, String) -> Unit = { ok, msg ->
                if (ok) {
                    com.manjugroups.m_connect.ui.common.Floater.success(msg)
                    setSelecting(false)
                } else {
                    com.manjugroups.m_connect.ui.common.Floater.warning(msg)
                }
            }
            if (enable) viewModel.bulkGrant(ids, done) else viewModel.bulkRevoke(ids, done)
        }
    }

    private fun openEnroll(item: LensStaffItem) {
        val staffId = item.staffId ?: return
        // Close the search keyboard: the next screen is the camera / photos.
        dismissSearchKeyboard()
        if (item.employeeCode.isNullOrBlank()) {
            com.manjugroups.m_connect.ui.common.Floater.warning(getString(R.string.lens_no_code))
            return
        }
        if ((item.savedPhotos ?: 0) > 0 || (item.enrollment?.faceSamples ?: 0) > 0) {
            // Saved photos (or already in Lens): see what's there first, then
            // Send to Lens, retake one or all, delete. Never straight to the camera.
            parentFragmentManager.pushDetail(
                LensCapturesFragment.newInstance(
                    staffId = staffId,
                    name = item.name.orEmpty(),
                    employeeCode = item.employeeCode,
                    existingSamples = item.enrollment?.faceSamples ?: 0,
                ),
            )
            return
        }
        pushEnroll(item, staffId)
    }

    private fun pushEnroll(item: LensStaffItem, staffId: String) {
        parentFragmentManager.pushDetail(
            LensEnrollFragment.newInstance(
                staffId = staffId,
                name = item.name.orEmpty(),
                employeeCode = item.employeeCode,
                existingSamples = item.enrollment?.faceSamples ?: 0,
            ),
        )
    }

    private fun dismissSearchKeyboard() {
        val field = _binding?.etLensSearch ?: return
        field.clearFocus()
        val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(field.windowToken, 0)
    }

    override fun onDestroyView() {
        skeletonAnim?.cancel()
        skeletonAnim = null
        _binding?.rvLensStaff?.adapter = null
        _binding = null
        super.onDestroyView()
    }

    private class StaffAdapter(
        private val onClick: (LensStaffItem) -> Unit,
    ) : ListAdapter<LensStaffItem, StaffAdapter.Holder>(Diff) {

        var selecting = false
            private set
        val selectedIds = linkedSetOf<String>()

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun setSelecting(on: Boolean) {
            selecting = on
            selectedIds.clear()
            notifyDataSetChanged()
        }

        fun toggle(staffId: String) {
            if (!selectedIds.add(staffId)) selectedIds.remove(staffId)
            val index = currentList.indexOfFirst { it.staffId == staffId }
            if (index >= 0) notifyItemChanged(index)
        }

        class Holder(val b: ItemLensStaffBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemLensStaffBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = getItem(position)
            val b = holder.b
            val ctx = b.root.context
            val name = item.name?.trim().takeUnless { it.isNullOrEmpty() } ?: "Unnamed staff"
            b.tvLensName.text = name
            b.tvLensMeta.text = listOfNotNull(
                item.employeeCode?.takeIf { it.isNotBlank() },
                item.department?.takeIf { it.isNotBlank() },
                item.designation?.takeIf { it.isNotBlank() },
            ).joinToString("  ·  ")

            // Avatar: photo or initials. Always dispose the recycled request
            // first so a fast scroll never paints another person's photo here.
            b.ivLensPhoto.dispose()
            val photo = ProfilePhotos.resolve(item.photoUrl)
            if (!photo.isNullOrBlank()) {
                b.ivLensPhoto.isVisible = true
                b.ivLensPhoto.load(photo) {
                    crossfade(true)
                    transformations(CircleCropTransformation())
                }
            } else {
                b.ivLensPhoto.setImageDrawable(null)
                b.ivLensPhoto.isVisible = false
            }
            b.tvLensInitials.text = initials(name)

            val hasCode = !item.employeeCode.isNullOrBlank()
            val enrollment = item.enrollment
            val samples = enrollment?.faceSamples ?: 0
            when {
                hasCode && item.reenroll != null -> {
                    b.tvLensStatus.text = ctx.getString(R.string.lens_badge_reenroll_on)
                    b.tvLensStatus.setBackgroundResource(R.drawable.bg_lens_badge_warning)
                    b.tvLensStatus.setTextColor(attrColor(b.root, R.attr.colorWarning))
                }
                hasCode && item.reenrollRequest?.status == "pending" -> {
                    b.tvLensStatus.text = ctx.getString(R.string.lens_badge_reenroll_requested)
                    b.tvLensStatus.setBackgroundResource(R.drawable.bg_lens_badge_warning)
                    b.tvLensStatus.setTextColor(attrColor(b.root, R.attr.colorWarning))
                }
                !hasCode -> {
                    b.tvLensStatus.text = ctx.getString(R.string.lens_no_code)
                    b.tvLensStatus.setBackgroundResource(R.drawable.bg_lens_badge_warning)
                    b.tvLensStatus.setTextColor(attrColor(b.root, R.attr.colorWarning))
                }
                samples > 0 -> {
                    val date = enrollment?.enrolledAt?.takeIf { it > 0 }?.let {
                        SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(it.toLong()))
                    }
                    b.tvLensStatus.text = if (date != null) {
                        ctx.getString(R.string.lens_enrolled_samples, samples, date)
                    } else {
                        ctx.getString(R.string.lens_enrolled_samples_no_date, samples)
                    }
                    b.tvLensStatus.setBackgroundResource(R.drawable.bg_lens_badge_enrolled)
                    b.tvLensStatus.setTextColor(attrColor(b.root, R.attr.colorSuccess))
                }
                (item.pendingPhotos ?: 0) > 0 -> {
                    // Saved while Lens was down / not configured: not lost, waiting.
                    b.tvLensStatus.text = ctx.getString(R.string.lens_saved_waiting)
                    b.tvLensStatus.setBackgroundResource(R.drawable.bg_lens_badge_warning)
                    b.tvLensStatus.setTextColor(attrColor(b.root, R.attr.colorWarning))
                }
                else -> {
                    b.tvLensStatus.text = ctx.getString(R.string.lens_not_enrolled)
                    b.tvLensStatus.setBackgroundResource(R.drawable.bg_lens_badge_pending)
                    b.tvLensStatus.setTextColor(attrColor(b.root, R.attr.colorForegroundSecondary))
                }
            }
            b.root.alpha = if (hasCode) 1f else 0.6f
            val id = item.staffId
            // Select mode: tick staff with an employee code (others can't be enrolled).
            b.cbLensStaffSelect.isVisible = selecting && hasCode
            b.cbLensStaffSelect.isChecked = id != null && id in selectedIds
            b.ivLensChevron.isVisible = hasCode && !selecting
            b.root.setOnClickListener { if (!selecting || hasCode) onClick(item) }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.b.ivLensPhoto.dispose()
            super.onViewRecycled(holder)
        }

        private fun initials(name: String): String =
            name.split(" ").filter { it.isNotBlank() }.take(2)
                .joinToString("") { it.first().uppercase() }
                .ifBlank { "?" }

        private fun attrColor(view: View, attr: Int): Int {
            val tv = android.util.TypedValue()
            view.context.theme.resolveAttribute(attr, tv, true)
            return tv.data
        }

        object Diff : DiffUtil.ItemCallback<LensStaffItem>() {
            override fun areItemsTheSame(oldItem: LensStaffItem, newItem: LensStaffItem) = oldItem.staffId == newItem.staffId
            override fun areContentsTheSame(oldItem: LensStaffItem, newItem: LensStaffItem) = oldItem == newItem
        }
    }

    companion object {
        /**
         * The staff directory: managers (super admin / lens.reenroll), plus
         * legacy lens.enroll holders until the server has self-enrollment.
         * See [LensAccess]; never the blanket isAdmin flag.
         */
        fun isAvailable(context: android.content.Context, session: SessionManager): Boolean =
            LensAccess.canSeeStaffList(context, session)
    }
}
