package com.manjugroups.m_connect.ui.marketing

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.text.InputFilter
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.SiteVisitOutcomeAnswersRequest
import com.manjugroups.m_connect.network.userMessage
import com.manjugroups.m_connect.ui.common.toastSafe
import kotlinx.coroutines.launch

/**
 * SV & CP update flow (MMS-278): the questions asked before the Booking /
 * Booking Follow Up outcome. Saves them on the SV (answers only, the outcome
 * itself is recorded by the existing booking / follow-up sheet), then returns
 * [RESULT_KEY] so the SV page opens that sheet.
 */
class SvOutcomeQuestionsBottomSheet : BottomSheetDialogFragment() {

    private val geoTrackApi by lazy { GeoTrackApi.create() }

    private var spIncome: Spinner? = null
    private var spBudget: Spinner? = null
    private var spRepayment: Spinner? = null
    private var rgProperty: RadioGroup? = null
    private var etRemarks: EditText? = null
    private var etOtherReason: EditText? = null
    private val reasonBoxes = linkedMapOf<String, CheckBox>()
    private var btnContinue: MaterialButton? = null
    private var tvError: TextView? = null

    private val siteVisitId: String get() = requireArguments().getString(ARG_SITE_VISIT_ID).orEmpty()
    private val outcome: String get() = requireArguments().getString(ARG_OUTCOME).orEmpty()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        root.addView(title(if (outcome == SvOutcomeAnswers.OUTCOME_BOOKING) "Booking" else "Booking Follow Up"))
        val prefilled = requireArguments().getBoolean(ARG_AI_PREFILLED, false)
        root.addView(
            hint(
                if (prefilled) "Filled by AI from the counselling recording. Check and change anything, then continue."
                else "Answer these questions, then continue to the outcome form.",
            ),
        )

        spIncome = spinner(SvOutcomeAnswers.INCOME_RANGES).also {
            root.addView(label("Income Range (monthly) *")); root.addView(it)
        }
        spBudget = spinner(SvOutcomeAnswers.BUDGETS).also {
            root.addView(label("Budget Preferred *")); root.addView(it)
        }
        spRepayment = spinner(SvOutcomeAnswers.REPAYMENT_MODES).also {
            root.addView(label("Repayment Mode *")); root.addView(it)
        }
        root.addView(label("Villa / Plot *"))
        rgProperty = RadioGroup(ctx).apply {
            orientation = RadioGroup.HORIZONTAL
            SvOutcomeAnswers.PROPERTY_TYPES.forEach { option ->
                addView(RadioButton(ctx).apply {
                    id = View.generateViewId()
                    tag = option.key
                    text = option.label
                    setPadding(dp(4), 0, dp(24), 0)
                })
            }
        }
        root.addView(rgProperty)

        if (outcome == SvOutcomeAnswers.OUTCOME_BOOKING) {
            root.addView(label("Reason for Booking *"))
            SvOutcomeAnswers.BOOKING_REASONS.forEach { option ->
                val box = CheckBox(ctx).apply { text = option.label }
                reasonBoxes[option.key] = box
                root.addView(box)
            }
            etOtherReason = EditText(ctx).apply {
                roundedField()
                hint = "Type the other reason"
                filters = arrayOf(InputFilter.LengthFilter(SvOutcomeAnswers.OTHER_REASON_MAX))
                visibility = View.GONE
            }
            root.addView(etOtherReason)
            reasonBoxes["other"]?.setOnCheckedChangeListener { _, checked ->
                etOtherReason?.visibility = if (checked) View.VISIBLE else View.GONE
            }
        }

        root.addView(label("Detailed Remarks *"))
        etRemarks = EditText(ctx).apply {
            roundedField()
            hint = "What the client said and what happens next"
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            filters = arrayOf(InputFilter.LengthFilter(SvOutcomeAnswers.REMARKS_MAX))
        }
        root.addView(etRemarks)

        applyPrefill()

        tvError = TextView(ctx).apply {
            setTextColor(Color.parseColor("#B42318"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(tvError)

        btnContinue = MaterialButton(ctx).apply {
            text = "Continue"
            isAllCaps = false
            setOnClickListener { submit() }
        }
        root.addView(btnContinue, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) })

        return ScrollView(ctx).apply { addView(root) }
    }

    /** AI suggestion values (our option keys); "unknown" or missing stays empty. */
    private fun applyPrefill() {
        val args = requireArguments()
        fun select(spinner: Spinner?, options: List<SvOutcomeAnswers.Option>, key: String?) {
            val index = options.indexOfFirst { it.key == key }
            if (index >= 0) spinner?.setSelection(index + 1)
        }
        select(spIncome, SvOutcomeAnswers.INCOME_RANGES, args.getString(ARG_INCOME))
        select(spBudget, SvOutcomeAnswers.BUDGETS, args.getString(ARG_BUDGET))
        select(spRepayment, SvOutcomeAnswers.REPAYMENT_MODES, args.getString(ARG_REPAYMENT))
        args.getString(ARG_PROPERTY)?.let { key ->
            rgProperty?.let { group ->
                for (i in 0 until group.childCount) {
                    val button = group.getChildAt(i) as? RadioButton ?: continue
                    if (button.tag == key) group.check(button.id)
                }
            }
        }
        args.getString(ARG_REMARKS)?.takeIf { it.isNotBlank() }?.let { etRemarks?.setText(it) }
        args.getStringArrayList(ARG_BOOKING_REASONS)?.forEach { key -> reasonBoxes[key]?.isChecked = true }
    }

    private fun draft(): SvOutcomeAnswers.Draft {
        fun selected(spinner: Spinner?, options: List<SvOutcomeAnswers.Option>): String? {
            val index = (spinner?.selectedItemPosition ?: 0) - 1
            return options.getOrNull(index)?.key
        }
        val propertyKey = rgProperty?.let { group ->
            group.findViewById<RadioButton>(group.checkedRadioButtonId)?.tag as? String
        }
        return SvOutcomeAnswers.Draft(
            incomeRange = selected(spIncome, SvOutcomeAnswers.INCOME_RANGES),
            budgetPreferred = selected(spBudget, SvOutcomeAnswers.BUDGETS),
            repaymentMode = selected(spRepayment, SvOutcomeAnswers.REPAYMENT_MODES),
            propertyType = propertyKey,
            detailedRemarks = etRemarks?.text?.toString().orEmpty(),
            bookingReasons = reasonBoxes.filterValues { it.isChecked }.keys.toList(),
            bookingReasonOther = etOtherReason?.text?.toString().orEmpty(),
        )
    }

    private fun submit() {
        val current = draft()
        SvOutcomeAnswers.validate(outcome, current)?.let { return showError(it) }
        if (siteVisitId.isBlank()) return showError("Site visit id is missing")
        showError(null)
        btnContinue?.isEnabled = false
        btnContinue?.text = "Saving…"
        viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                geoTrackApi.saveSiteVisitOutcomeAnswers(
                    SessionManager(requireContext()).bearerToken,
                    SiteVisitOutcomeAnswersRequest(
                        id = siteVisitId,
                        outcome = outcome,
                        outcomeAnswers = SvOutcomeAnswers.payload(outcome, current),
                    ),
                )
            }
            if (!isAdded) return@launch
            val response = result.getOrNull()
            if (response?.success == true) {
                setFragmentResult(RESULT_KEY, bundleOf(KEY_SITE_VISIT_ID to siteVisitId, KEY_OUTCOME to outcome))
                dismissAllowingStateLoss()
                return@launch
            }
            btnContinue?.isEnabled = true
            btnContinue?.text = "Continue"
            val message = response?.error?.takeIf { it.isNotBlank() }
                ?: result.exceptionOrNull()?.userMessage("Could not save the answers. Try again.")
                ?: "Could not save the answers. Try again."
            showError(message)
            toastSafe(message)
        }
    }

    private fun showError(message: String?) {
        tvError?.text = message.orEmpty()
        tvError?.visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun spinner(options: List<SvOutcomeAnswers.Option>): Spinner {
        val labels = listOf("Choose") + options.map { it.label }
        return Spinner(requireContext()).apply {
            adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, labels)
            // Rounded box like the app's other form fields, with the arrow
            // drawn on the right (a custom background replaces the default one).
            val arrow = ContextCompat.getDrawable(requireContext(), R.drawable.ic_chevron_down)?.mutate()?.apply {
                setTint(Color.parseColor("#667085"))
            }
            background = if (arrow == null) roundedBox() else LayerDrawable(arrayOf(roundedBox(), arrow)).apply {
                setLayerGravity(1, Gravity.END or Gravity.CENTER_VERTICAL)
                setLayerSize(1, dp(18), dp(18))
                setLayerInsetEnd(1, dp(12))
            }
            setPadding(dp(4), 0, dp(36), 0)
            minimumHeight = dp(48)
        }
    }

    /** White box, 1dp grey border, 10dp corners (bg_cp_creation_input_box). */
    private fun roundedBox() = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(10).toFloat()
        setColor(Color.WHITE)
        setStroke(dp(1), Color.parseColor("#D0D5DD"))
    }

    private fun EditText.roundedField() {
        background = roundedBox()
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }

    private fun title(text: String) = TextView(requireContext()).apply {
        this.text = text
        setTextColor(Color.parseColor("#1D2939"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun hint(text: String) = TextView(requireContext()).apply {
        this.text = text
        setTextColor(Color.parseColor("#667085"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun label(text: String) = TextView(requireContext()).apply {
        this.text = text
        setTextColor(Color.parseColor("#344054"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(14), 0, dp(4))
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        const val RESULT_KEY = "sv_outcome_questions_saved"
        const val KEY_SITE_VISIT_ID = "siteVisitId"
        const val KEY_OUTCOME = "outcome"
        private const val ARG_SITE_VISIT_ID = "siteVisitId"
        private const val ARG_OUTCOME = "outcome"
        private const val ARG_AI_PREFILLED = "aiPrefilled"
        private const val ARG_INCOME = "incomeRange"
        private const val ARG_BUDGET = "budgetPreferred"
        private const val ARG_REPAYMENT = "repaymentMode"
        private const val ARG_PROPERTY = "propertyType"
        private const val ARG_REMARKS = "detailedRemarks"
        private const val ARG_BOOKING_REASONS = "bookingReasons"

        /** [ai] pre-fills the form from the AI suggestion; staff can change anything. */
        fun newInstance(
            siteVisitId: String,
            outcome: String,
            ai: com.manjugroups.m_connect.network.SvAiSuggestion? = null,
        ) = SvOutcomeQuestionsBottomSheet().apply {
            arguments = Bundle().apply {
                putString(ARG_SITE_VISIT_ID, siteVisitId)
                putString(ARG_OUTCOME, outcome)
                if (ai != null) {
                    putBoolean(ARG_AI_PREFILLED, true)
                    putString(ARG_INCOME, ai.incomeRange)
                    putString(ARG_BUDGET, ai.budgetPreferred)
                    putString(ARG_REPAYMENT, ai.repaymentMode)
                    putString(ARG_PROPERTY, ai.propertyType)
                    putString(ARG_REMARKS, ai.summary)
                    // Booking reasons only when the AI also chose Booking.
                    if (outcome == SvOutcomeAnswers.OUTCOME_BOOKING) {
                        putStringArrayList(ARG_BOOKING_REASONS, ArrayList(ai.bookingReasons.orEmpty()))
                    }
                }
            }
        }
    }
}
