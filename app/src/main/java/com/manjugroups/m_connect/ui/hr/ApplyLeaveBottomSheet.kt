package com.manjugroups.m_connect.ui.hr

import com.manjugroups.m_connect.ui.common.toastSafe

import android.app.Dialog
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.manjugroups.m_connect.ui.common.AppToast as Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.setFragmentResultListener
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.ApplyLeaveRequest
import com.manjugroups.m_connect.network.confirmedCredits
import com.manjugroups.m_connect.ui.common.MonthYearPicker
import com.manjugroups.m_connect.ui.common.ButtonLoader
import com.manjugroups.m_connect.ui.common.SkeletonUtils
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import java.util.Calendar
import java.util.Locale
import com.manjugroups.m_connect.ui.common.showOnce

class ApplyLeaveBottomSheet : BottomSheetDialogFragment() {

    private lateinit var session: SessionManager
    private val api = ApiService.create()
    private var isSubmitting = false
    private var applicationSubmitted = false
    private var formToken: String? = null
    private var formStaffId: String? = null
    private fun isCurrentForm() = !formToken.isNullOrBlank() && !formStaffId.isNullOrBlank() &&
        session.token == formToken && session.staffId == formStaffId
    private val unpaidUnavailable: Boolean get() = arguments?.getBoolean("unpaid_unavailable") == true &&
        arguments?.getString("balance_owner") == formStaffId

    // Fallback used only when the HR policy can't be fetched; the live list
    // comes from the policy allocations (see loadLeaveTypes) and mirrors the
    // Product-approved mobile categories. Keep this explicit so policy data
    // cannot re-introduce Casual/Sick/Earned into the category sheet.
    private var leaveTypes = listOf("unpaid", "compensatory")
    private var selectedLeaveType: String = "unpaid"
    private var selectedFromMillis: Long? = null
    private var selectedToMillis: Long? = null
    // Web parity: a half day is an OPTION ON the chosen leave type, not a
    // category of its own. As its own category the app had to GUESS which
    // balance to book it against ("first type that isn't half_day"), so the
    // staff could never choose. Now they pick the type, then tick this.
    private var isHalfDay: Boolean = false
    private var selectedSession: String = "Morning"

    // Comp Off: the credit pool the "Compensatory Off" category spends from.
    // A credit is valid only within its earned calendar month, so picking a
    // credit constrains which day can be taken (see showDurationSheet).
    private var compCredits: List<com.manjugroups.m_connect.network.CompOffCredit> = emptyList()
    private var selectedCredit: com.manjugroups.m_connect.network.CompOffCredit? = null
    private var compCreditsLoaded = false
    private var compCreditsLoading = false
    // MMS-290: true only once the credit list actually came back. A failed
    // fetch leaves it false, so Comp Off stays pickable (unknown != empty).
    private var compCreditsFetched = false

    private val leaveDates = LeaveApplicationDates()
    private val labelDateFormat = leaveDates.displayFormatter("dd MMM yyyy")

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = BottomSheetDialog(requireContext(), theme)
        // ADJUST_RESIZE keeps the focused input above the soft keyboard;
        // without it the keyboard covers the lower fields and the submit
        // button with no way to scroll them back into view.
        dialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
        dialog.setOnShowListener { di ->
            val sheet = (di as BottomSheetDialog)
                .findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.let {
                it.setBackgroundColor(Color.TRANSPARENT)
                it.elevation = 0f
                // Full-height so the Submit footer pins to the bottom while the
                // form scrolls behind it.
                it.layoutParams = it.layoutParams.apply {
                    height = android.view.ViewGroup.LayoutParams.MATCH_PARENT
                }
                val behavior = BottomSheetBehavior.from(it)
                behavior.peekHeight = resources.displayMetrics.heightPixels
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
                behavior.isDraggable = true
            }
        }
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.bottom_sheet_apply_leave, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        session = SessionManager(requireContext())
        if (formToken == null) { formToken = session.token; formStaffId = session.staffId }
        if (!isCurrentForm()) { dismissAllowingStateLoss(); return }

        val fieldLeaveCategory = view.findViewById<View>(R.id.fieldLeaveCategory)
        val fieldLeaveDuration = view.findViewById<View>(R.id.fieldLeaveDuration)
        val etReason = view.findViewById<EditText>(R.id.etReason)
        val btnSubmit = view.findViewById<View>(R.id.btnSubmit)

        val fieldCompCredit = view.findViewById<View>(R.id.fieldCompCredit)

        fieldLeaveCategory.setOnClickListener { showCategorySheet() }
        fieldLeaveDuration.setOnClickListener { showDurationSheet() }
        fieldCompCredit.setOnClickListener { showCompCreditSheet() }
        btnSubmit.setOnClickListener { promptSubmitConfirmation() }

        // Half-day toggle. Tapping the whole row flips it (the checkbox is
        // decorative so the tap target is the full row, matching the other
        // fields in this sheet).
        val layoutHalfDayToggle = view.findViewById<View>(R.id.layoutHalfDayToggle)
        val cbHalfDay = view.findViewById<android.widget.CheckBox>(R.id.cbHalfDay)
        layoutHalfDayToggle?.setOnClickListener {
            isHalfDay = !isHalfDay
            cbHalfDay?.isChecked = isHalfDay
            // A half day is a single day: collapse any range the user had
            // already picked rather than silently submitting only its first day.
            if (isHalfDay && selectedFromMillis != null && selectedToMillis != selectedFromMillis) {
                selectedToMillis = selectedFromMillis
                updateDurationLabel()
            }
            applyTypeUi()
            updateSubmitButtonState()
        }

        // Setup session buttons for Half Day
        val btnSessionMorning = view.findViewById<View>(R.id.btnSessionMorning)
        val btnSessionAfternoon = view.findViewById<View>(R.id.btnSessionAfternoon)
        val tvSessionMorning = view.findViewById<TextView>(R.id.tvSessionMorning)
        val tvSessionAfternoon = view.findViewById<TextView>(R.id.tvSessionAfternoon)

        fun updateSessionUi() {
            if (selectedSession == "Morning") {
                btnSessionMorning?.setBackgroundResource(R.drawable.bg_leave_sheet_option_selected)
                tvSessionMorning?.setTextColor(Color.parseColor("#1D4ED8"))
                btnSessionAfternoon?.setBackgroundResource(R.drawable.bg_leave_sheet_option)
                tvSessionAfternoon?.setTextColor(Color.parseColor("#344054"))
            } else {
                btnSessionMorning?.setBackgroundResource(R.drawable.bg_leave_sheet_option)
                tvSessionMorning?.setTextColor(Color.parseColor("#344054"))
                btnSessionAfternoon?.setBackgroundResource(R.drawable.bg_leave_sheet_option_selected)
                tvSessionAfternoon?.setTextColor(Color.parseColor("#1D4ED8"))
            }
        }

        btnSessionMorning?.setOnClickListener {
            selectedSession = "Morning"
            updateSessionUi()
        }
        btnSessionAfternoon?.setOnClickListener {
            selectedSession = "Afternoon"
            updateSessionUi()
        }

        // Setup real-time validation text watcher on reason input
        etReason.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateSubmitButtonState()
            }
        })

        // Listen once at view-create so multiple sheet opens reuse the
        // same handler. The sheet emits a single boolean signalling
        // whether the user confirmed; we drop the result on the floor
        // when false and dismiss naturally.
        setFragmentResultListener(SubmitLeaveConfirmSheet.RESULT_KEY) { _, bundle ->
            val confirmed = bundle.getBoolean(SubmitLeaveConfirmSheet.KEY_CONFIRMED, false)
            if (confirmed) submitLeave()
        }

        updateDurationLabel()
        loadLeaveTypes()
        // MMS-290: fetch comp-off credits up front so the category sheet can
        // mark "Compensatory … · Unavailable" when there are none.
        loadCompCredits()
        applyTypeUi()
        updateSessionUi()
        updateSubmitButtonState() // Initial disable
    }

    private fun updateSubmitButtonState() {
        val view = view ?: return
        val btnSubmit = view.findViewById<View>(R.id.btnSubmit)

        val isEnabled = !isSubmitting && !applicationSubmitted && !(selectedLeaveType == "unpaid" && unpaidUnavailable) && if (selectedLeaveType == "compensatory") {
            selectedCredit != null && selectedFromMillis != null
        } else {
            selectedFromMillis != null && selectedToMillis != null &&
                view.findViewById<EditText>(R.id.etReason).text?.toString()?.trim()?.isNotEmpty() == true
        }

        if (isEnabled || isSubmitting) {
            btnSubmit.setBackgroundResource(R.drawable.bg_apply_leave_btn_enabled)
            btnSubmit.isEnabled = true
        } else {
            btnSubmit.setBackgroundResource(R.drawable.bg_apply_leave_btn_disabled)
            btnSubmit.isEnabled = false
        }
    }

    /**
     * Swap the form between the three modes driven by the selected category:
     * normal leave (duration range + description), half-day (adds the
     * morning/afternoon session picker) and Compensatory Off (credit picker +
     * a single in-month date, no free-text reason — matching the web flow).
     */
    private fun applyTypeUi() {
        val view = view ?: return
        view.findViewById<TextView>(R.id.tvLeaveCategoryValue).text = prettyType(selectedLeaveType) +
            if (selectedLeaveType == "unpaid" && unpaidUnavailable) " · Unavailable" else ""
        val layoutHalfDaySession = view.findViewById<View>(R.id.layoutHalfDaySession)
        val layoutCompCredit = view.findViewById<View>(R.id.layoutCompCredit)
        val layoutDescription = view.findViewById<View>(R.id.layoutDescription)
        val lblLeaveDuration = view.findViewById<TextView>(R.id.lblLeaveDuration)

        val isComp = selectedLeaveType == "compensatory"

        val layoutHalfDayToggle = view.findViewById<View>(R.id.layoutHalfDayToggle)
        layoutHalfDayToggle?.visibility =
            if (selectedLeaveType.isNotBlank()) View.VISIBLE else View.GONE
        view.findViewById<android.widget.CheckBox>(R.id.cbHalfDay)?.isChecked = isHalfDay
        layoutHalfDaySession?.visibility = if (isHalfDay) View.VISIBLE else View.GONE
        layoutCompCredit?.visibility = if (isComp) View.VISIBLE else View.GONE
        layoutDescription?.visibility = if (isComp) View.GONE else View.VISIBLE
        lblLeaveDuration?.text =
            if (isComp) "Comp Off Date" else if (isHalfDay) "Leave Date" else "Leave Duration"

        if (isComp) loadCompCredits()
    }

    /**
     * Validate the form locally before opening the confirmation sheet
     * so the user doesn't see the "Submit Leave" double-check modal
     * just to be told their description is blank. Same checks
     * submitLeave() runs — keeping them in sync.
     */
    private fun promptSubmitConfirmation() {
        if (isSubmitting || applicationSubmitted) return
        if (selectedLeaveType == "unpaid" && unpaidUnavailable) {
            toastSafe("Unpaid leave limit used up. Choose Comp Off if you have credits.")
            return
        }
        if (selectedLeaveType == "compensatory") {
            if (selectedCredit == null) {
                toastSafe("Select a comp-off credit")
                return
            }
            if (selectedFromMillis == null) {
                toastSafe("Select the day to take")
                return
            }
            SubmitLeaveConfirmSheet
                .newInstance()
                .showOnce(parentFragmentManager, "submit_leave_confirm")
            return
        }

        val fromMillis = selectedFromMillis
        val toMillis = selectedToMillis

        if (fromMillis == null || toMillis == null) {
            toastSafe("Select leave duration")
            return
        }
        if (toMillis < fromMillis) {
            toastSafe("To date must be on or after from date")
            return
        }
        if (leaveDates.isPastDay(fromMillis)) {
            toastSafe(HrApplicationDates.LEAVE_PAST_MESSAGE)
            return
        }
        if (view?.findViewById<EditText>(R.id.etReason)?.text?.toString()?.trim().isNullOrEmpty()) {
            toastSafe("Enter a reason for the leave")
            return
        }
        SubmitLeaveConfirmSheet
            .newInstance()
            .showOnce(parentFragmentManager, "submit_leave_confirm")
    }

    private fun loadLeaveTypes() {
        leaveTypes = listOf("unpaid", "compensatory")
        if (selectedLeaveType !in leaveTypes) selectedLeaveType = "unpaid"
        view?.findViewById<TextView>(R.id.tvLeaveCategoryValue)?.text = prettyType(selectedLeaveType)
        applyTypeUi()
        updateSubmitButtonState()
    }

    private fun loadCompCredits(openWhenLoaded: Boolean = false) {
        if (!isCurrentForm() || compCreditsLoading) return
        if (compCreditsLoaded) {
            renderCompCreditState()
            if (openWhenLoaded) showCompCreditSheet()
            return
        }
        compCreditsLoading = true
        val bearer = "Bearer $formToken"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (!isCurrentForm()) return@launch
                val resp = api.getCompOffCredits(bearer)
                if (!isCurrentForm()) return@launch
                compCredits = resp.confirmedCredits()
                compCreditsFetched = true
                compCreditsLoaded = true
                if (openWhenLoaded && compCredits.isNotEmpty()) showCompCreditSheet()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (error: Exception) {
                if (isCurrentForm() && openWhenLoaded) toastSafe(parseErrorMessage(error))
            } finally {
                compCreditsLoading = false
                if (isCurrentForm()) renderCompCreditState()
            }
        }
    }

    /** Reflect the loaded credit pool: show the empty hint or leave the picker
     *  ready, and keep the submit button in sync. */
    private fun renderCompCreditState() {
        val view = view ?: return
        if (selectedLeaveType != "compensatory") return
        val tvCompEmpty = view.findViewById<TextView>(R.id.tvCompEmpty)
        val fieldCompCredit = view.findViewById<View>(R.id.fieldCompCredit)
        val hasCredits = compCredits.isNotEmpty()
        tvCompEmpty?.visibility = if (hasCredits) View.GONE else View.VISIBLE
        tvCompEmpty?.text = if (!compCreditsFetched) "Comp-off credits have not loaded. Tap the credit field to retry."
            else "No comp-off credits available."
        fieldCompCredit?.isEnabled = !compCreditsLoading && (!compCreditsFetched || hasCredits)
        fieldCompCredit?.alpha = if (!compCreditsFetched || hasCredits) 1f else 0.5f
        updateSubmitButtonState()
    }

    private fun showCompCreditSheet() {
        if (!compCreditsLoaded) { loadCompCredits(openWhenLoaded = true); return }
        if (compCredits.isEmpty()) {
            toastSafe("No comp-off credits available")
            return
        }
        val dialog = BottomSheetDialog(requireContext())
        dialog.setOnShowListener { di ->
            val sheet = (di as BottomSheetDialog).findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.let {
                it.setBackgroundColor(Color.TRANSPARENT)
                it.elevation = 0f
            }
        }
        val content = layoutInflater.inflate(R.layout.bottom_sheet_leave_category, null)
        dialog.setContentView(content)

        content.findViewById<TextView>(R.id.tvSheetTitle)?.text = "Comp Off Credit"
        content.findViewById<TextView>(R.id.tvSheetSubtitle)?.text = "Select a credit to spend"

        val container = content.findViewById<LinearLayout>(R.id.leaveCategoryContainer)
        val closeButton = content.findViewById<TextView>(R.id.btnCloseSheet)
        val submitButton = content.findViewById<TextView>(R.id.btnSubmitSheet)

        var selectedIndex = compCredits.indexOfFirst { it.id == selectedCredit?.id }

        val rows = mutableListOf<View>()
        compCredits.forEachIndexed { index, credit ->
            val row = layoutInflater.inflate(R.layout.item_leave_sheet_option, container, false)
            row.findViewById<TextView>(R.id.tvOption).text = compCreditLabel(credit)

            val isSelected = index == selectedIndex
            row.setBackgroundResource(
                if (isSelected) R.drawable.bg_leave_sheet_option_selected
                else R.drawable.bg_leave_sheet_option
            )
            row.findViewById<ImageView>(R.id.ivOptionCheck).setImageResource(
                if (isSelected) R.drawable.ic_leave_radio_selected
                else R.drawable.ic_leave_radio_unselected
            )
            row.setOnClickListener {
                selectedIndex = index
                rows.forEachIndexed { rowIndex, v ->
                    val sel = rowIndex == selectedIndex
                    v.setBackgroundResource(
                        if (sel) R.drawable.bg_leave_sheet_option_selected
                        else R.drawable.bg_leave_sheet_option
                    )
                    v.findViewById<ImageView>(R.id.ivOptionCheck).setImageResource(
                        if (sel) R.drawable.ic_leave_radio_selected
                        else R.drawable.ic_leave_radio_unselected
                    )
                }
                submitButton.setBackgroundResource(R.drawable.bg_apply_leave_btn_enabled)
                submitButton.isEnabled = true
            }
            rows.add(row)
            container.addView(row)
        }

        val hasSelection = selectedIndex >= 0
        submitButton.setBackgroundResource(
            if (hasSelection) R.drawable.bg_apply_leave_btn_enabled else R.drawable.bg_apply_leave_btn_disabled
        )
        submitButton.isEnabled = hasSelection

        closeButton.setOnClickListener { dialog.dismiss() }
        submitButton.setOnClickListener {
            if (selectedIndex >= 0) {
                val credit = compCredits[selectedIndex]
                val changed = credit.id != selectedCredit?.id
                selectedCredit = credit
                view?.findViewById<TextView>(R.id.tvCompCreditValue)?.text = compCreditLabel(credit)
                // A new credit can invalidate a previously-picked date (must be
                // in the credit's earned month) — clear it so the user re-picks.
                if (changed) {
                    selectedFromMillis = null
                    selectedToMillis = null
                    updateDurationLabel()
                }
                dialog.dismiss()
                updateSubmitButtonState()
            }
        }
        dialog.show()
    }

    private fun compCreditLabel(credit: com.manjugroups.m_connect.network.CompOffCredit): String {
        val earned = credit.earnedDate?.let { formatIsoLabel(it) } ?: "Credit"
        val expires = credit.expiresAt?.let { formatIsoLabel(it) }
        return if (expires != null) "Earned $earned · valid till $expires" else "Earned $earned"
    }

    private fun formatIsoLabel(iso: String): String {
        return try {
            val d = leaveDates.parseWireDay(iso)
            if (d != null) labelDateFormat.format(d) else iso
        } catch (_: Exception) {
            iso
        }
    }

    private fun submitLeave() {
        if (isSubmitting || applicationSubmitted || !isCurrentForm()) return
        if (selectedLeaveType == "unpaid" && unpaidUnavailable) return
        if (selectedLeaveType == "compensatory") {
            submitCompOff()
            return
        }

        val fromMillis = selectedFromMillis
        val toMillis = selectedToMillis
        val etReason = view?.findViewById<EditText>(R.id.etReason)
        val reason = etReason?.text?.toString()?.trim().orEmpty()

        if (fromMillis == null || toMillis == null) {
            toastSafe("Select leave duration")
            return
        }
        if (toMillis < fromMillis) {
            toastSafe("To date must be on or after from date")
            return
        }
        if (leaveDates.isPastDay(fromMillis)) {
            toastSafe(HrApplicationDates.LEAVE_PAST_MESSAGE)
            return
        }
        if (reason.isBlank()) {
            toastSafe("Enter a reason for the leave")
            return
        }

        val range = leaveDates.wireRange(fromMillis, toMillis, isHalfDay)
        val from = range.fromDate
        val to = range.toDate

        val btnSubmit = view?.findViewById<View>(R.id.btnSubmit)

        isSubmitting = true
        updateSubmitButtonState()
        btnSubmit?.let { ButtonLoader.start(it, "Applying") }

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (!isCurrentForm()) return@launch
                val resp = api.applyLeave(
                    "Bearer $formToken",
                    ApplyLeaveRequest(
                        // The half day comes out of the balance the staff
                        // actually chose, and always covers a single day.
                        leaveType = selectedLeaveType,
                        fromDate = from,
                        toDate = if (isHalfDay) from else to,
                        reason = if (isHalfDay) "[$selectedSession] $reason".trim() else reason,
                        isHalfDay = if (isHalfDay) true else null,
                        halfDaySession = if (isHalfDay) selectedSession.lowercase() else null,
                        halfDayType = if (isHalfDay) selectedSession.lowercase() else null
                    )
                )
                if (!isCurrentForm()) return@launch
                if (resp.success) {
                    applicationSucceeded()
                } else {
                    toastSafe(resp.error ?: "Failed")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrentForm()) toastSafe(parseErrorMessage(e))
            } finally {
                isSubmitting = false
                btnSubmit?.let { ButtonLoader.stop(it) }
                updateSubmitButtonState()
            }
        }
    }

    /** Spend the selected comp-off credit on the chosen day. */
    private fun submitCompOff() {
        if (isSubmitting || applicationSubmitted || !isCurrentForm()) return
        val credit = selectedCredit
        val dayMillis = selectedFromMillis
        if (credit == null) {
            toastSafe("Select a comp-off credit")
            return
        }
        if (dayMillis == null) {
            toastSafe("Select the day to take")
            return
        }
        if (leaveDates.isPastDay(dayMillis)) {
            toastSafe(HrApplicationDates.LEAVE_PAST_MESSAGE)
            return
        }
        val date = leaveDates.wireDay(dayMillis)

        val btnSubmit = view?.findViewById<View>(R.id.btnSubmit)

        isSubmitting = true
        updateSubmitButtonState()
        btnSubmit?.let { ButtonLoader.start(it, "Applying") }

        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (!isCurrentForm()) return@launch
                val resp = api.applyCompOff(
                    "Bearer $formToken",
                    com.manjugroups.m_connect.network.ApplyCompOffRequest(
                        creditId = credit.id,
                        date = date,
                        isHalfDay = if (isHalfDay) true else null,
                        halfDaySession = if (isHalfDay) selectedSession.lowercase() else null,
                    )
                )
                if (!isCurrentForm()) return@launch
                if (resp.success) {
                    applicationSucceeded()
                } else {
                    toastSafe(resp.error ?: "Failed")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrentForm()) toastSafe(parseErrorMessage(e))
            } finally {
                isSubmitting = false
                btnSubmit?.let { ButtonLoader.stop(it) }
                updateSubmitButtonState()
            }
        }
    }

    private fun showCategorySheet() {
        val dialog = BottomSheetDialog(requireContext())
        dialog.setOnShowListener { di ->
            val sheet = (di as BottomSheetDialog).findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.let {
                it.setBackgroundColor(Color.TRANSPARENT)
                it.elevation = 0f
            }
        }
        val content = layoutInflater.inflate(R.layout.bottom_sheet_leave_category, null)
        dialog.setContentView(content)

        val container = content.findViewById<LinearLayout>(R.id.leaveCategoryContainer)
        val closeButton = content.findViewById<TextView>(R.id.btnCloseSheet)
        val submitButton = content.findViewById<TextView>(R.id.btnSubmitSheet)

        var selectedIndex = leaveTypes.indexOf(selectedLeaveType)

        val rows = mutableListOf<View>()
        leaveTypes.forEachIndexed { index, type ->
            val row = layoutInflater.inflate(R.layout.item_leave_sheet_option, container, false)
            // MMS-290: a type with nothing to spend reads "<Type> · Unavailable"
            // and can't be picked (a disabled row never fires its click). Today
            // only Comp Off has a balance in this picker.
            val typeAvailable = if (type == "unpaid") !unpaidUnavailable else type != "compensatory" ||
                HrApplyAvailability.compOffAvailable(compCreditsFetched, compCredits.size)
            row.findViewById<TextView>(R.id.tvOption).text =
                if (typeAvailable) prettyType(type) else "${prettyType(type)} · ${HrApplyButtonBinder.UNAVAILABLE_LABEL}"
            if (!typeAvailable) {
                row.isEnabled = false
                row.alpha = 0.5f
                if (index == selectedIndex) selectedIndex = -1
            }
            
            val isSelected = index == selectedIndex
            row.setBackgroundResource(
                if (isSelected) R.drawable.bg_leave_sheet_option_selected
                else R.drawable.bg_leave_sheet_option
            )
            row.findViewById<ImageView>(R.id.ivOptionCheck).setImageResource(
                if (isSelected) R.drawable.ic_leave_radio_selected
                else R.drawable.ic_leave_radio_unselected
            )

            row.setOnClickListener {
                selectedIndex = index
                rows.forEachIndexed { rowIndex, view ->
                    val isRowSelected = rowIndex == selectedIndex
                    view.setBackgroundResource(
                        if (isRowSelected) R.drawable.bg_leave_sheet_option_selected
                        else R.drawable.bg_leave_sheet_option
                    )
                    view.findViewById<ImageView>(R.id.ivOptionCheck).setImageResource(
                        if (isRowSelected) R.drawable.ic_leave_radio_selected
                        else R.drawable.ic_leave_radio_unselected
                    )
                }
                submitButton.setBackgroundResource(R.drawable.bg_apply_leave_btn_enabled)
                submitButton.isEnabled = true
            }
            rows.add(row)
            container.addView(row)
        }

        // Set initial state for submit button
        if (selectedIndex >= 0) {
            submitButton.setBackgroundResource(R.drawable.bg_apply_leave_btn_enabled)
            submitButton.isEnabled = true
        } else {
            submitButton.setBackgroundResource(R.drawable.bg_apply_leave_btn_disabled)
            submitButton.isEnabled = false
        }

        closeButton.setOnClickListener { dialog.dismiss() }
        submitButton.setOnClickListener {
            if (selectedIndex >= 0) {
                val selected = leaveTypes[selectedIndex]
                val previous = selectedLeaveType
                selectedLeaveType = selected
                view?.findViewById<TextView>(R.id.tvLeaveCategoryValue)?.text = prettyType(selected)

                // Comp Off dates are constrained to the chosen credit's month, so
                // any date picked under another category is no longer valid.
                if (selected == "compensatory" && previous != "compensatory") {
                    selectedFromMillis = null
                    selectedToMillis = null
                    updateDurationLabel()
                }

                dialog.dismiss()
                applyTypeUi()
                updateSubmitButtonState()
            }
        }

        dialog.show()
    }

    private fun showDurationSheet() {
        val isComp = selectedLeaveType == "compensatory"
        // Comp Off must be spent within the credit's earned month; the day it
        // was earned (the weekly-off/holiday worked) can't be taken back.
        val compEarnedMillis: Long? = if (isComp) {
            val credit = selectedCredit
            if (credit == null) {
                toastSafe("Select a comp-off credit first")
                return
            }
            credit.earnedDate?.let { leaveDates.parseWireDay(it) }
        } else null

        val dialog = BottomSheetDialog(requireContext())
        dialog.setOnShowListener { di ->
            val sheet = (di as BottomSheetDialog).findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.let {
                it.setBackgroundColor(Color.TRANSPARENT)
                it.elevation = 0f
            }
        }
        val content = layoutInflater.inflate(R.layout.bottom_sheet_leave_duration, null)
        dialog.setContentView(content)

        val monthLabel = content.findViewById<TextView>(R.id.tvMonthLabel)
        val prevMonth = content.findViewById<ImageView>(R.id.btnPrevMonth)
        val nextMonth = content.findViewById<ImageView>(R.id.btnNextMonth)
        val grid = content.findViewById<android.widget.GridLayout>(R.id.calendarGrid)
        val submitButton = content.findViewById<TextView>(R.id.btnDurationSubmit)
        val closeButton = content.findViewById<TextView>(R.id.btnDurationClose)

        val monthFormat = leaveDates.displayFormatter("MMMM yyyy")
        val dayFormat = leaveDates.displayFormatter("d")

        // Comp Off locks the calendar to the credit's earned month.
        if (isComp) {
            prevMonth?.visibility = View.INVISIBLE
            nextMonth?.visibility = View.INVISIBLE
        }

        val displayMonth = leaveDates.calendar().apply {
            timeInMillis = when {
                isComp && compEarnedMillis != null -> compEarnedMillis
                else -> selectedFromMillis ?: leaveDates.startOfToday()
            }
            set(Calendar.DAY_OF_MONTH, 1)
            clearTime()
        }

        val currentMonthStart = leaveDates.calendar().apply {
            timeInMillis = leaveDates.startOfToday()
            set(Calendar.DAY_OF_MONTH, 1)
        }
        if (displayMonth.before(currentMonthStart)) displayMonth.timeInMillis = currentMonthStart.timeInMillis
        // A selection kept from an earlier day may now be in the past.
        var tempFrom = selectedFromMillis?.takeUnless { leaveDates.isPastDay(it) }
        var tempTo = if (tempFrom == null) null else selectedToMillis

        lateinit var renderCalendar: () -> Unit

        fun buildDayCell(dayMillis: Long?, inCurrentMonth: Boolean): TextView {
            val cell = TextView(requireContext())
            val col = grid.childCount % 7
            val params = android.widget.GridLayout.LayoutParams(
                android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f),
                android.widget.GridLayout.spec(col, 1f)
            )
            params.width = 0
            params.height = dp(30)
            params.setMargins(dp(1), dp(1), dp(1), dp(1))
            cell.layoutParams = params
            cell.gravity = android.view.Gravity.CENTER
            cell.textSize = 12f

            if (dayMillis == null) {
                cell.text = ""
                return cell
            }

            val dayCalendar = leaveDates.calendar(dayMillis)
            cell.text = dayFormat.format(dayCalendar.time)

            val from = tempFrom
            val to = tempTo
            val isStart = from != null && sameDay(dayMillis, from)
            val isEnd = to != null && sameDay(dayMillis, to)
            val inRange = from != null && to != null && dayMillis in minOf(from, to)..maxOf(from, to)
            // For comp-off, the earned day itself is not selectable.
            val isEarnedDay = isComp && compEarnedMillis != null && sameDay(dayMillis, compEarnedMillis)
            // Leave can't be applied for a past day.
            val isPast = leaveDates.isPastDay(dayMillis)
            val selectable = inCurrentMonth && !isEarnedDay && !isPast

            when {
                !inCurrentMonth || isEarnedDay || isPast -> {
                    cell.setTextColor(ContextCompat.getColor(requireContext(), R.color.lt_foreground_muted))
                }
                isStart || isEnd -> {
                    cell.setBackgroundResource(R.drawable.bg_leave_day_selected)
                    cell.setTextColor(ContextCompat.getColor(requireContext(), android.R.color.white))
                }
                inRange -> {
                    cell.setBackgroundResource(R.drawable.bg_leave_day_range)
                    cell.setTextColor(ContextCompat.getColor(requireContext(), R.color.lt_foreground_primary))
                }
                leaveDates.isToday(dayMillis) -> {
                    // Today — accent ring so the user can orient without it
                    // reading as a selection.
                    cell.setBackgroundResource(R.drawable.bg_leave_day_today)
                    cell.setTextColor(android.graphics.Color.parseColor("#0B61CA"))
                }
                else -> {
                    cell.background = null
                    cell.setTextColor(ContextCompat.getColor(requireContext(), R.color.lt_foreground_primary))
                }
            }

            if (selectable) {
                cell.setOnClickListener {
                    if (isHalfDay || isComp) {
                        tempFrom = dayMillis
                        tempTo = dayMillis
                    } else {
                        if (tempFrom == null || tempTo != null) {
                            tempFrom = dayMillis
                            tempTo = null
                        } else if (dayMillis < tempFrom!!) {
                            tempTo = tempFrom
                            tempFrom = dayMillis
                        } else {
                            tempTo = dayMillis
                        }
                    }
                    renderCalendar()
                }
            }
            return cell
        }

        renderCalendar = {
            monthLabel.text = monthFormat.format(displayMonth.time)
            grid.removeAllViews()
            if (!isComp) {
                prevMonth.visibility = if (displayMonth.after(currentMonthStart)) View.VISIBLE else View.INVISIBLE
            }

            val firstVisible = displayMonth.clone() as Calendar
            val monthStartWeekday = firstVisible.get(Calendar.DAY_OF_WEEK) - 1
            firstVisible.add(Calendar.DAY_OF_MONTH, -monthStartWeekday)

            repeat(42) { offset ->
                val day = firstVisible.clone() as Calendar
                day.add(Calendar.DAY_OF_MONTH, offset)
                day.clearTime()
                val inCurrent =
                    day.get(Calendar.MONTH) == displayMonth.get(Calendar.MONTH) &&
                        day.get(Calendar.YEAR) == displayMonth.get(Calendar.YEAR)
                grid.addView(buildDayCell(day.timeInMillis, inCurrent))
            }
        }

        prevMonth.setOnClickListener {
            if (!displayMonth.after(currentMonthStart)) return@setOnClickListener
            displayMonth.add(Calendar.MONTH, -1)
            displayMonth.set(Calendar.DAY_OF_MONTH, 1)
            displayMonth.clearTime()
            renderCalendar()
        }

        nextMonth.setOnClickListener {
            displayMonth.add(Calendar.MONTH, 1)
            displayMonth.set(Calendar.DAY_OF_MONTH, 1)
            displayMonth.clearTime()
            renderCalendar()
        }

        if (!isComp) {
            monthLabel.setOnClickListener {
                MonthYearPicker.show(requireContext(), displayMonth) { year, month ->
                    displayMonth.set(Calendar.YEAR, year)
                    displayMonth.set(Calendar.MONTH, month)
                    displayMonth.set(Calendar.DAY_OF_MONTH, 1)
                    displayMonth.clearTime()
                    if (displayMonth.before(currentMonthStart)) displayMonth.timeInMillis = currentMonthStart.timeInMillis
                    renderCalendar()
                }
            }
        }

        submitButton.setOnClickListener {
            val pickedFrom = tempFrom
            if (pickedFrom == null) {
                toastSafe("Select leave start date")
                return@setOnClickListener
            }
            val pickedTo = tempTo ?: pickedFrom
            selectedFromMillis = minOf(pickedFrom, pickedTo)
            selectedToMillis = maxOf(pickedFrom, pickedTo)
            updateDurationLabel()
            dialog.dismiss()
            updateSubmitButtonState()
        }

        closeButton.setOnClickListener { dialog.dismiss() }

        renderCalendar()
        dialog.show()
    }

    private fun updateDurationLabel() {
        val fromMillis = selectedFromMillis
        val toMillis = selectedToMillis
        val tvLeaveDurationValue = view?.findViewById<TextView>(R.id.tvLeaveDurationValue) ?: return
        tvLeaveDurationValue.text = when {
            fromMillis == null || toMillis == null -> "Select Duration"
            sameDay(fromMillis, toMillis) -> labelDateFormat.format(fromMillis)
            else -> "${labelDateFormat.format(fromMillis)} - ${labelDateFormat.format(toMillis)}"
        }
    }

    private fun prettyType(value: String): String {
        // Explicit labels mirroring the web leave-type dropdown so the two
        // stay in lockstep. Unknown/custom policy types fall through to the
        // generic title-case formatter below.
        when (value.lowercase(Locale.getDefault())) {
            "casual" -> return "Casual Leave"
            "sick" -> return "Sick Leave"
            "earned" -> return "Earned Leave"
            "unpaid" -> return "Unpaid Leave"
            "compensatory" -> return "Compensatory Leave"
        }
        val base = value
            .replace('_', ' ')
            .split(" ")
            .filter { it.isNotBlank() }
            .joinToString(" ") { part ->
                part.replaceFirstChar { char ->
                    if (char.isLowerCase()) char.titlecase(Locale.getDefault()) else char.toString()
                }
            }
        return if (base.lowercase().contains("leave")) base else "$base Leave"
    }

    private fun applicationSucceeded() {
        applicationSubmitted = true
        val manager = parentFragmentManager
        manager.setFragmentResult(RESULT_KEY_APPLIED, Bundle().apply { putBoolean("success", true) })
        dismissAllowingStateLoss()
        LeaveSubmittedSuccessSheet.newInstance().showOnce(manager, "leave_submitted_success")
    }

    private fun parseErrorMessage(error: Throwable): String = HrApplicationError.message(error, "Leave")

    private fun sameDay(firstMillis: Long, secondMillis: Long): Boolean {
        return leaveDates.sameDay(firstMillis, secondMillis)
    }

    private fun Calendar.clearTime() {
        leaveDates.clearTime(this)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    companion object {
        const val RESULT_KEY_APPLIED = "apply_leave_applied_result"
        
        fun newInstance(unpaidUnavailable: Boolean = false, balanceOwner: String? = null): ApplyLeaveBottomSheet =
            ApplyLeaveBottomSheet().apply {
                arguments = Bundle().apply {
                    putBoolean("unpaid_unavailable", unpaidUnavailable)
                    putString("balance_owner", balanceOwner)
                }
            }
    }
}
