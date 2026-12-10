package com.manjugroups.m_connect.ui.lens

import android.animation.ObjectAnimator
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResult
import androidx.fragment.app.setFragmentResultListener
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.dispose
import coil.load
import com.manjugroups.m_connect.ui.common.AppBottomSheets
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentLensCapturesBinding
import com.manjugroups.m_connect.databinding.ItemLensCaptureBinding
import com.manjugroups.m_connect.ui.common.Floater
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import com.manjugroups.m_connect.ui.common.pushDetail
import kotlinx.coroutines.launch

/**
 * A staff member's saved Lens photos, in two modes:
 *
 * - **Manager** (staff list → a person): per pose retake or delete; Send to
 *   Lens; Retake all; Delete all; and, once the server has self-enrollment,
 *   enable re-enroll for ticked photos or all photos, or turn it off.
 *   Delete removes our stored photo only; it never calls Lens.
 * - **Self** ("My face enrollment", Home task card): the signed-in staff
 *   member's own photos from /api/lens/me. Enroll the first time; re-enroll
 *   only what a manager enabled; otherwise request a re-enroll.
 *   No delete, no Send to Lens, no free retake.
 */
class LensCapturesFragment : Fragment() {

    private var _binding: FragmentLensCapturesBinding? = null
    private val binding get() = _binding!!
    private val viewModel: LensCapturesViewModel by viewModels()
    private lateinit var session: SessionManager
    private var skeletonAnim: ObjectAnimator? = null

    private val selfMode by lazy { requireArguments().getBoolean(ARG_SELF, false) }
    private val argStaffId by lazy { requireArguments().getString(ARG_STAFF_ID).orEmpty() }
    private val argName by lazy { requireArguments().getString(ARG_NAME).orEmpty() }
    private val argCode by lazy { requireArguments().getString(ARG_CODE) }
    private val existingSamples by lazy { requireArguments().getInt(ARG_EXISTING, 0) }

    /** Self mode reads these from the session / server. */
    private val staffId: String get() = if (selfMode) session.staffId.orEmpty() else argStaffId
    private val staffName: String get() = if (selfMode) session.userName.orEmpty() else argName
    private val employeeCode: String?
        get() = if (selfMode) LensMeStore.state.value.me?.employeeCode ?: argCode else argCode

    /** Manager: Select mode and the ticked poses. */
    private var selecting = false
    private val selected = linkedSetOf<LensPose>()
    private var manageReenroll = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentLensCapturesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onResume() {
        super.onResume()
        (activity as? com.manjugroups.m_connect.MainActivity)
            ?.setTopBarAppearance(android.graphics.Color.WHITE, true, fullBleed = true)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // No keyboard on this screen (e.g. still open from the staff search).
        (requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(view.windowToken ?: requireActivity().window.decorView.windowToken, 0)
        session = SessionManager(requireContext())
        val allowed = if (selfMode) LensAccess.canSeeSelf(requireContext(), session)
        else LensAccess.canOpenStaff(requireContext(), session, argStaffId)
        if (!allowed || staffId.isBlank()) {
            parentFragmentManager.popBackStack()
            return
        }
        manageReenroll = !selfMode && LensAccess.canManageReenroll(requireContext(), session)
        com.manjugroups.m_connect.ui.common.StatusBarInsets.padHeader(binding.lensCapturesHeader, fixedHeight = true)
        binding.tvLensCapName.text = when {
            selfMode -> getString(R.string.lens_self_title)
            else -> argName.ifBlank { getString(R.string.lens_captures_title) }
        }

        binding.btnLensCapSend.setOnClickListener {
            Floater.info("Sending the photos to Lens…")
            viewModel.sendPending(session.bearerToken, staffId, ::onActionDone)
        }
        binding.btnLensCapRetakeAll.setOnClickListener { pushFullCapture(replace = true) }
        binding.btnLensCapDeleteAll.setOnClickListener { confirmDelete(null, null) }
        binding.btnLensCapSelect.setOnClickListener {
            selecting = !selecting
            selected.clear()
            render(viewModel.state.value)
        }

        // A retake / (re-)enrollment from this screen finished: reload and tell the list.
        setFragmentResultListener(ENROLL_KEY) { _, _ ->
            reload()
            notifyChanged()
        }

        if (!viewModel.state.value.loaded) reload(silent = false)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::render)
            }
        }
    }

    private fun reload(silent: Boolean = true) {
        viewModel.load(session.bearerToken, staffId, silent = silent, self = selfMode)
        if (selfMode) LensMeStore.refresh(requireContext(), session.bearerToken, session.staffId, force = true)
    }

    private fun onActionDone(ok: Boolean, message: String) {
        if (ok) {
            Floater.success(message)
            notifyChanged()
        } else {
            Floater.warning(message)
        }
    }

    private fun notifyChanged() {
        setFragmentResult(RESULT_KEY, Bundle().apply { putString(ARG_STAFF_ID, staffId) })
        if (selfMode) LensMeStore.refresh(requireContext(), session.bearerToken, session.staffId, force = true)
    }

    private fun pushFullCapture(replace: Boolean) {
        parentFragmentManager.pushDetail(
            LensEnrollFragment.newInstance(
                staffId = staffId,
                name = staffName,
                employeeCode = employeeCode,
                existingSamples = if (selfMode) (viewModel.state.value.enrollment?.faceSamples ?: 0) else existingSamples,
                replace = replace,
                resultKey = ENROLL_KEY,
            ),
        )
    }

    private fun render(state: LensCapturesUiState) {
        val b = _binding ?: return
        if (state.loading) {
            b.lensCapSkeletonScroll.isVisible = true
            if (skeletonAnim == null) skeletonAnim = SkeletonLoader.show(b.lensCapSkeleton, count = 4)
        } else {
            skeletonAnim?.cancel()
            skeletonAnim = null
            b.lensCapSkeleton.removeAllViews()
            b.lensCapSkeletonScroll.isVisible = false
        }

        val busy = state.busy != null
        val count = state.captures.size
        b.tvLensCapMeta.text = listOfNotNull(
            employeeCode?.takeIf { it.isNotBlank() },
            resources.getQuantityString(R.plurals.lens_captures_count, count, count),
        ).joinToString("  ·  ")
        val samples = state.enrollment?.faceSamples ?: 0
        b.tvLensCapStatus.text = when {
            state.error != null && !state.loaded -> state.error
            state.waiting > 0 -> getString(R.string.lens_captures_status_waiting, state.waiting)
            samples > 0 && count == 0 -> getString(R.string.lens_captures_status_enrolled_none, samples)
            samples > 0 -> getString(R.string.lens_captures_status_enrolled, samples)
            count == 0 && selfMode -> getString(R.string.lens_self_status_none)
            count == 0 -> getString(R.string.lens_captures_status_none)
            else -> getString(R.string.lens_captures_status_enrolled, count)
        }
        // Waiting for Lens is the admin's job (Send to Lens), not the staff member's.
        b.tvLensCapStatus.setTextColor(
            attrColor(if (state.waiting > 0 && !selfMode) R.attr.colorWarning else R.attr.colorForegroundSecondary),
        )

        renderBanner(state)
        if (selfMode) renderSelfActions(state, busy) else renderManagerActions(state, busy, count)
        renderGrid(state, busy)
    }

    private fun renderBanner(state: LensCapturesUiState) {
        val b = _binding ?: return
        val grant = state.grant
        val request = state.request
        val by = { name: String? -> name?.takeIf { it.isNotBlank() } ?: getString(R.string.lens_admin_label) }
        val text: String? = when {
            selfMode && grant != null -> if (grant.all == true) {
                getString(R.string.lens_banner_grant_all, by(grant.grantedByName))
            } else {
                getString(R.string.lens_banner_grant_some, by(grant.grantedByName), LensSelfRules.scopeLabel(grant.all, grant.poses))
            }
            selfMode && request?.status == "pending" ->
                getString(R.string.lens_banner_request_pending, LensSelfRules.scopeLabel(request.all, request.poses))
            selfMode && request?.status == "rejected" -> request.decisionNote?.takeIf { it.isNotBlank() }
                ?.let { getString(R.string.lens_banner_request_rejected_note, by(request.decidedByName), it) }
                ?: getString(R.string.lens_banner_request_rejected, by(request.decidedByName))
            !selfMode && grant != null ->
                getString(R.string.lens_banner_staff_grant, LensSelfRules.scopeLabel(grant.all, grant.poses), by(grant.grantedByName))
            !selfMode && request?.status == "pending" -> getString(
                R.string.lens_banner_staff_request,
                LensSelfRules.scopeLabel(request.all, request.poses),
                request.reason?.takeIf { it.isNotBlank() }?.let { ": “$it”" } ?: ".",
            )
            else -> null
        }
        b.tvLensCapBanner.isVisible = text != null
        b.tvLensCapBanner.text = text
    }

    private fun renderSelfActions(state: LensCapturesUiState, busy: Boolean) {
        val b = _binding ?: return
        val actions = LensSelfRules.selfActions(state.task, state.grant, state.request, state.captures)
        b.btnLensCapSelect.isVisible = false
        b.btnLensCapSend.isVisible = false
        b.lensCapAdminRow.isVisible = false

        // Enroll my face (first time) / Re-enroll all photos (manager enabled all).
        val primary = when {
            actions.reenrollAll -> getString(R.string.lens_self_reenroll_all)
            actions.enrollFirstTime -> getString(R.string.lens_self_enroll)
            else -> null
        }
        b.btnLensCapPrimary.isVisible = primary != null && state.loaded
        b.btnLensCapPrimary.text = primary
        b.btnLensCapPrimary.isEnabled = !busy
        b.btnLensCapPrimary.setOnClickListener { pushFullCapture(replace = actions.reenrollAll) }

        // Request re-enroll / Cancel request.
        val secondary = when {
            actions.canCancelRequest -> getString(R.string.lens_self_cancel_request)
            actions.canRequest -> getString(R.string.lens_self_request)
            else -> null
        }
        b.btnLensCapReenroll.isVisible = secondary != null && state.loaded
        b.btnLensCapReenroll.text = if (state.busy == "request" || state.busy == "cancel") "…" else secondary
        b.btnLensCapReenroll.isEnabled = !busy
        b.btnLensCapReenroll.setOnClickListener {
            if (actions.canCancelRequest) {
                viewModel.cancelRequest(session.bearerToken, ::onActionDone)
            } else {
                LensReenrollRequestSheet.show(requireContext(), state.captures) { all, poses, reason ->
                    viewModel.request(session.bearerToken, all, poses, reason, ::onActionDone)
                }
            }
        }
    }

    private fun renderManagerActions(state: LensCapturesUiState, busy: Boolean, count: Int) {
        val b = _binding ?: return
        b.btnLensCapSelect.isVisible = manageReenroll && state.loaded
        b.btnLensCapSelect.text = getString(if (selecting) R.string.lens_select_cancel else R.string.lens_select)

        if (selecting) {
            // Select mode: only the "enable for ticked photos" action.
            b.btnLensCapSend.isVisible = false
            b.lensCapAdminRow.isVisible = false
            b.btnLensCapReenroll.isVisible = false
            b.btnLensCapPrimary.isVisible = true
            b.btnLensCapPrimary.text = if (selected.size == 1) getString(R.string.lens_enable_selected_one)
            else getString(R.string.lens_enable_selected, selected.size)
            b.btnLensCapPrimary.isEnabled = !busy && selected.isNotEmpty()
            b.btnLensCapPrimary.setOnClickListener {
                val poses = selected.toList()
                viewModel.grant(session.bearerToken, staffId, all = false, poses = poses) { ok, msg ->
                    if (ok) {
                        selecting = false
                        selected.clear()
                    }
                    onActionDone(ok, msg)
                }
            }
            return
        }

        b.btnLensCapPrimary.isVisible = false
        b.lensCapAdminRow.isVisible = true
        b.btnLensCapSend.isVisible = state.waiting > 0
        b.btnLensCapSend.text = if (state.busy == "send") getString(R.string.lens_sending)
        else getString(R.string.lens_captures_send, state.waiting)
        b.btnLensCapSend.isEnabled = !busy
        b.btnLensCapRetakeAll.isEnabled = !busy && state.loaded
        b.btnLensCapDeleteAll.isVisible = count > 0
        b.btnLensCapDeleteAll.isEnabled = !busy

        // Enable re-enroll (all photos) / Turn off re-enroll.
        b.btnLensCapReenroll.isVisible = manageReenroll && state.loaded
        b.btnLensCapReenroll.text = when {
            state.busy == "grant" || state.busy == "revoke" -> "…"
            state.grant != null -> getString(R.string.lens_turn_off)
            else -> getString(R.string.lens_enable_all)
        }
        b.btnLensCapReenroll.isEnabled = !busy
        b.btnLensCapReenroll.setOnClickListener {
            if (state.grant != null) {
                viewModel.revoke(session.bearerToken, staffId, ::onActionDone)
            } else {
                viewModel.grant(session.bearerToken, staffId, all = true, poses = emptyList(), onDone = ::onActionDone)
            }
        }
    }

    private fun renderGrid(state: LensCapturesUiState, busy: Boolean) {
        val b = _binding ?: return
        val grid = b.lensCapGrid
        // The 3 photos a new enrollment takes, plus old side views that still exist.
        val poses = LensPose.guidedOrder + LensPose.legacy.filter { state.photoFor(it) != null }
        if (grid.childCount != poses.size) {
            grid.removeAllViews()
            val gap = (8 * resources.displayMetrics.density).toInt()
            poses.forEachIndexed { index, _ ->
                val item = ItemLensCaptureBinding.inflate(layoutInflater, grid, false)
                item.root.layoutParams = GridLayout.LayoutParams(
                    GridLayout.spec(index / 2), GridLayout.spec(index % 2, 1f),
                ).apply {
                    width = 0
                    setMargins(if (index % 2 == 0) 0 else gap / 2, gap, if (index % 2 == 0) gap / 2 else 0, 0)
                }
                grid.addView(item.root)
            }
        }
        val granted = LensSelfRules.grantedPoses(state.grant)
        val selfActions = if (selfMode) LensSelfRules.selfActions(state.task, state.grant, state.request, state.captures) else null
        poses.forEachIndexed { index, pose ->
            val item = ItemLensCaptureBinding.bind(grid.getChildAt(index))
            val photo = state.photoFor(pose)
            item.tvLensCapPose.text = if (pose.required || pose in LensPose.legacy) pose.label else "${pose.label} · ${getString(R.string.lens_optional)}"
            val inLens = photo?.lensStatus == "enrolled"
            item.tvLensCapState.text = when {
                photo == null -> getString(R.string.lens_captures_none)
                inLens -> getString(R.string.lens_captures_in_lens)
                else -> getString(R.string.lens_captures_waiting)
            }
            item.tvLensCapState.setTextColor(
                attrColor(
                    when {
                        photo == null -> R.attr.colorForegroundMuted
                        inLens -> R.attr.colorSuccess
                        else -> R.attr.colorWarning
                    },
                ),
            )
            val url = photo?.url
            if (item.ivLensCap.tag != url) {
                item.ivLensCap.tag = url
                item.ivLensCap.dispose()
                if (url.isNullOrBlank()) item.ivLensCap.setImageDrawable(null)
                else item.ivLensCap.load(url) { crossfade(true) }
            }
            item.tvLensCapEmpty.isVisible = photo == null
            item.tvLensCapReenroll.isVisible = pose in granted && !selecting

            // Select mode (managers): the whole tile toggles; per-photo buttons hide.
            item.cbLensCapSelect.isVisible = selecting
            item.cbLensCapSelect.isChecked = pose in selected
            if (selecting) {
                item.btnLensCapRetake.isVisible = false
                item.btnLensCapDelete.isVisible = false
                item.root.setOnClickListener {
                    if (!selected.add(pose)) selected.remove(pose)
                    render(viewModel.state.value)
                }
                return@forEachIndexed
            }
            item.root.setOnClickListener(null)
            item.root.isClickable = false

            // Self: retake only an enabled pose; never delete.
            // Managers: an EMPTY optional side view offers no Capture. Lens refuses
            // the extreme angle, so the button was a dead end (3 required angles
            // already enrol the person). An existing optional photo can still be retaken.
            // Old more_* side views: view and delete only, never retaken (same as iPhone).
            val canRetake = pose in LensPose.guidedOrder &&
                (if (selfMode) pose in selfActions!!.retakePoses else true)
            item.btnLensCapRetake.isVisible = canRetake
            item.btnLensCapRetake.text = getString(if (photo == null) R.string.lens_capture_pose else R.string.lens_retake)
            item.btnLensCapRetake.isEnabled = !busy && state.loaded
            item.btnLensCapRetake.setOnClickListener {
                parentFragmentManager.pushDetail(
                    LensEnrollFragment.newSinglePose(staffId, staffName, employeeCode, pose, ENROLL_KEY),
                )
            }
            item.btnLensCapDelete.isVisible = !selfMode && photo != null
            item.btnLensCapDelete.isEnabled = !busy
            item.btnLensCapDelete.text = if (state.busy == photo?.captureId) "…" else getString(R.string.lens_captures_delete)
            item.btnLensCapDelete.setOnClickListener { confirmDelete(photo?.captureId, pose) }
        }
    }

    private fun confirmDelete(captureId: String?, pose: LensPose?) {
        val name = staffName.ifBlank { "this staff member" }
        val count = viewModel.state.value.captures.size
        val one = captureId != null && pose != null
        // Shared sheet: Mconnect buttons, red Delete (never the stock dialog).
        AppBottomSheets.showConfirm(
            ctx = requireContext(),
            title = getString(if (one) R.string.lens_captures_delete_title else R.string.lens_captures_delete_all_title),
            message = if (one) {
                getString(R.string.lens_captures_delete_body, pose!!.label.lowercase(), name)
            } else {
                getString(R.string.lens_captures_delete_all_body, count, name)
            },
            confirmLabel = getString(if (one) R.string.lens_captures_delete else R.string.lens_captures_delete_all),
            destructive = true,
        ) {
            viewModel.delete(session.bearerToken, staffId, captureId, ::onActionDone)
        }
    }

    private fun attrColor(attr: Int): Int {
        val tv = TypedValue()
        requireContext().theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    override fun onDestroyView() {
        skeletonAnim?.cancel()
        skeletonAnim = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        /** Sent to the staff list when photos changed here. */
        const val RESULT_KEY = "lens_captures_changed"
        /** Result key for enrollments started from this screen. */
        private const val ENROLL_KEY = "lens_captures_enrolled"
        private const val ARG_STAFF_ID = "staffId"
        private const val ARG_NAME = "name"
        private const val ARG_CODE = "employeeCode"
        private const val ARG_EXISTING = "existingSamples"
        private const val ARG_SELF = "self"

        /** Manager: a staff member's photos (from the staff list). */
        fun newInstance(staffId: String, name: String, employeeCode: String?, existingSamples: Int) =
            LensCapturesFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_STAFF_ID, staffId)
                    putString(ARG_NAME, name)
                    putString(ARG_CODE, employeeCode)
                    putInt(ARG_EXISTING, existingSamples)
                }
            }

        /** "My face enrollment": the signed-in staff member's own photos. */
        fun newSelf() = LensCapturesFragment().apply {
            arguments = Bundle().apply { putBoolean(ARG_SELF, true) }
        }
    }
}
