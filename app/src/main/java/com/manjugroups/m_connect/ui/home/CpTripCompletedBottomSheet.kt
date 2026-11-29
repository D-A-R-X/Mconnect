package com.manjugroups.m_connect.ui.home

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.setFragmentResult
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.manjugroups.m_connect.R

/**
 * End of a CP trip. With no arguments: "Trip Completed" for a client not
 * seen. [outcomeCompleted]: "Outcome Completed" with the outcome chosen
 * (MMS-279), or "Outcome Saved" while it waits for GM approval.
 * "Back to Home" sends [RESULT_KEY].
 */
class CpTripCompletedBottomSheet : BottomSheetDialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = BottomSheetDialog(requireContext(), theme)
        dialog.setOnShowListener { di ->
            val sheet = (di as BottomSheetDialog)
                .findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.let {
                it.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                val behavior = BottomSheetBehavior.from(it)
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
            }
        }
        isCancelable = false
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.dialog_cp_trip_completed, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = arguments
        if (args != null && args.containsKey(ARG_TITLE)) {
            view.findViewById<TextView>(R.id.tvCpCompleteTitle).text = args.getString(ARG_TITLE)
            view.findViewById<TextView>(R.id.tvCpCompleteMessage).text = args.getString(ARG_MESSAGE)
            val outcome = args.getString(ARG_OUTCOME_LABEL)
            view.findViewById<View>(R.id.layoutCpCompleteInfo).visibility =
                if (outcome.isNullOrBlank()) View.GONE else View.VISIBLE
            view.findViewById<TextView>(R.id.tvCpCompleteInfoIcon).text = args.getString(ARG_ICON) ?: "✓"
            view.findViewById<TextView>(R.id.tvCpCompleteInfoTitle).text = outcome
            view.findViewById<TextView>(R.id.tvCpCompleteInfoSub).text = args.getString(ARG_OUTCOME_NOTE)
        }
        view.findViewById<TextView>(R.id.btnCpCompleteBackHome).setOnClickListener {
            setFragmentResult(RESULT_KEY, bundleOf(KEY_DONE to true))
            dismissAllowingStateLoss()
        }
    }

    companion object {
        const val RESULT_KEY = "cp_trip_completed_result"
        const val KEY_DONE = "done"

        private const val ARG_TITLE = "arg_title"
        private const val ARG_MESSAGE = "arg_message"
        private const val ARG_OUTCOME_LABEL = "arg_outcome_label"
        private const val ARG_OUTCOME_NOTE = "arg_outcome_note"
        private const val ARG_ICON = "arg_icon"

        /**
         * Client not met on a Same Area SV's CP: the SV is not cancelled; the GM
         * confirms it or sends the CP back to the staff.
         */
        fun clientNotMetWaitingForGm() = CpTripCompletedBottomSheet().apply {
            arguments = bundleOf(
                ARG_TITLE to "Sent to GM",
                ARG_MESSAGE to "You marked that you did not see the client. The GM will confirm the site visit or send this CP back to you.",
                ARG_OUTCOME_LABEL to "Client not seen",
                ARG_OUTCOME_NOTE to "Waiting for GM approval",
                ARG_ICON to "!",
            )
        }

        /** "Outcome Completed" (or "Outcome Saved" while waiting for GM approval). */
        fun outcomeCompleted(outcomeLabel: String?, waitingForGmApproval: Boolean) =
            CpTripCompletedBottomSheet().apply {
                arguments = bundleOf(
                    ARG_TITLE to if (waitingForGmApproval) "Outcome Saved" else "Outcome Completed",
                    ARG_MESSAGE to if (waitingForGmApproval) {
                        "The outcome is saved and waiting for GM approval."
                    } else {
                        "The outcome is recorded and this CP visit is complete."
                    },
                    ARG_OUTCOME_LABEL to outcomeLabel,
                    ARG_OUTCOME_NOTE to if (waitingForGmApproval) "Waiting for GM approval" else "Outcome recorded",
                )
            }
    }
}
