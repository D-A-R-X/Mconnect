package com.manjugroups.m_connect.ui.lens

import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResultListener
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentLensGateBinding
import com.manjugroups.m_connect.ui.common.MconnectButtons
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The screen over the whole app until the staff member's face is enrolled
 * (task "enroll"), or re-enrolled while an admin has it enabled (task
 * "reenroll"). It has no way out except doing it: the host never lets Back
 * leave, and the server lifts it once the photos are saved (LensGateHost).
 *
 * The capture runs inside this fragment (child fragment), so a finished
 * capture returns here and the gate only goes away when /api/lens/me says the
 * task is done. Admin-side help: an admin can enroll the person from
 * Apps > HR > Lens, or switch the requirement off on the server.
 */
class LensGateFragment : Fragment() {

    private var _binding: FragmentLensGateBinding? = null
    private val binding get() = _binding!!
    private lateinit var session: SessionManager

    private val staffId get() = session.staffId.orEmpty()
    private val staffName get() = session.userName.orEmpty()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentLensGateBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        session = SessionManager(requireContext())

        childFragmentManager.addOnBackStackChangedListener {
            val capturing = childFragmentManager.backStackEntryCount > 0
            _binding?.gateChild?.isVisible = capturing
            // Back from the capture: re-check /api/lens/me (parity with iOS onDismiss)
            // and let the host lift the gate once the task is done.
            if (!capturing) {
                refreshNow()
                host()?.evaluate()
            }
        }
        // A capture saved photos: ask the server again, a few times (the first
        // answer can race the save). The gate lifts when the task is gone.
        childFragmentManager.setFragmentResultListener(LensEnrollFragment.RESULT_KEY, viewLifecycleOwner) { _, _ ->
            confirmWithServer()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                LensMeStore.state.collect { render(it) }
            }
        }
        refreshNow()
    }

    private fun host(): LensGateHost? = (activity as? com.manjugroups.m_connect.MainActivity)?.lensGateHost

    private fun refreshNow() {
        LensMeStore.refresh(requireContext(), session.bearerToken, session.staffId, force = true)
    }

    private fun confirmWithServer() {
        viewLifecycleOwner.lifecycleScope.launch {
            binding.tvGateStatus.isVisible = true
            binding.tvGateStatus.text = getString(R.string.lens_gate_checking)
            repeat(3) {
                refreshNow()
                delay(2_000)
                if (LensMeStore.state.value.task == null && LensMeStore.state.value.answered) return@launch
            }
            _binding?.tvGateStatus?.text = getString(R.string.lens_gate_check_again)
        }
    }

    /** Capture screen inside the gate: pop it. True when something was closed. */
    fun popChild(): Boolean {
        if (childFragmentManager.backStackEntryCount == 0) return false
        childFragmentManager.popBackStack()
        return true
    }

    /** The host may lift the gate only when no capture screen is open. */
    fun canDismiss(): Boolean = childFragmentManager.backStackEntryCount == 0

    private fun render(state: LensMeStore.State) {
        val b = _binding ?: return
        val mine = state.staffId == session.staffId
        val task = (if (mine) state.task else null)
            ?: LensMeStore.cachedTask(requireContext(), session.staffId)
            ?: return
        val grant = if (mine) state.me?.reenroll else null
        val reenroll = task == LensSelfRules.Task.REENROLL
        val allPhotos = grant?.all == true || (reenroll && grant == null)
        val action = LensGatePolicy.action(task, allPhotos)

        b.tvGateTitle.text = getString(if (reenroll) R.string.lens_gate_title_reenroll else R.string.lens_gate_title_enroll)
        b.tvGateBody.text = when (action) {
            LensGatePolicy.Action.FULL_ENROLL -> getString(R.string.lens_gate_body_enroll)
            LensGatePolicy.Action.FULL_REPLACE -> getString(R.string.lens_gate_body_reenroll_all)
            LensGatePolicy.Action.RETAKE_POSES ->
                getString(R.string.lens_gate_body_reenroll_some, LensSelfRules.scopeLabel(false, grant?.poses))
        }

        val poses = if (action == LensGatePolicy.Action.RETAKE_POSES) LensSelfRules.grantedPoses(grant).toList() else emptyList()
        b.gatePoseList.isVisible = poses.isNotEmpty()
        if (poses.isNotEmpty()) renderPoseList(poses, state, grant?.grantedAt)
        // The grant names only old side views the app no longer takes: nothing to
        // capture here, so say who can fix it instead of showing an empty list.
        val nothingToTake = action == LensGatePolicy.Action.RETAKE_POSES && poses.isEmpty() && !state.loading

        b.btnGatePrimary.isVisible = action != LensGatePolicy.Action.RETAKE_POSES
        b.btnGatePrimary.text = getString(
            if (action == LensGatePolicy.Action.FULL_ENROLL) R.string.lens_self_enroll else R.string.lens_self_reenroll_all,
        )
        b.btnGatePrimary.isEnabled = childFragmentManager.backStackEntryCount == 0
        b.btnGatePrimary.setOnClickListener { openFull(replace = action == LensGatePolicy.Action.FULL_REPLACE, state) }

        if (state.loading) {
            b.tvGateStatus.isVisible = true
            b.tvGateStatus.text = getString(R.string.lens_gate_checking)
        } else if (nothingToTake) {
            b.tvGateStatus.isVisible = true
            b.tvGateStatus.text = getString(R.string.lens_gate_ask_admin)
        } else if (b.tvGateStatus.text == getString(R.string.lens_gate_ask_admin)) {
            b.tvGateStatus.isVisible = false
        } else if (b.tvGateStatus.text == getString(R.string.lens_gate_checking)) {
            b.tvGateStatus.isVisible = false
        }
    }

    private fun renderPoseList(poses: List<LensPose>, state: LensMeStore.State, grantedAt: Double?) {
        val list = binding.gatePoseList
        list.removeAllViews()
        val ctx = requireContext()
        val dp = resources.displayMetrics.density
        poses.sortedBy { LensPose.allOrder.indexOf(it) }.forEach { pose ->
            val done = state.me?.captures.orEmpty().any {
                it.pose == pose.key && (it.capturedAt ?: 0.0) > (grantedAt ?: 0.0)
            }
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            }
            row.addView(
                TextView(ctx).apply {
                    text = if (done) "${pose.label}  ✓" else pose.label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(attr(if (done) R.attr.colorSuccess else R.attr.colorForegroundPrimary))
                    runCatching { ResourcesCompat.getFont(ctx, R.font.inter_semibold) }.getOrNull()?.let { typeface = it }
                        ?: run { typeface = Typeface.DEFAULT_BOLD }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.addView(
                MconnectButtons.create(
                    ctx, MconnectButtons.Kind.SECONDARY,
                    getString(if (done) R.string.lens_retake else R.string.lens_capture_pose),
                    compact = true,
                ) { openPose(pose, state) },
            )
            list.addView(row)
        }
    }

    private fun existingSamples(state: LensMeStore.State): Int = state.me?.enrollment?.faceSamples ?: 0

    private fun openFull(replace: Boolean, state: LensMeStore.State) {
        openChild(
            LensEnrollFragment.newInstance(
                staffId = staffId,
                name = staffName,
                employeeCode = state.me?.employeeCode,
                existingSamples = existingSamples(state),
                replace = replace,
            ),
        )
    }

    private fun openPose(pose: LensPose, state: LensMeStore.State) {
        openChild(
            LensEnrollFragment.newSinglePose(
                staffId, staffName, state.me?.employeeCode, pose, LensEnrollFragment.RESULT_KEY,
            ),
        )
    }

    private fun openChild(fragment: Fragment) {
        if (childFragmentManager.backStackEntryCount > 0) return
        childFragmentManager.beginTransaction()
            .replace(R.id.gateChild, fragment)
            .addToBackStack("lens_gate_capture")
            .commit()
        binding.gateChild.isVisible = true
    }

    private fun attr(attr: Int): Int {
        val tv = TypedValue()
        requireContext().theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
