package com.manjugroups.m_connect.ui.marketing

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.AssignFollowUpCpRequest
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.StaffData
import com.manjugroups.m_connect.network.userMessage
import com.manjugroups.m_connect.ui.common.toastSafe
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

/**
 * SV & CP update flow (MMS-278): after a Booking Follow Up outcome the Site
 * Incharge assigns a CP for this client to a field staff with a date. The
 * server creates a normal Follow-up CP linked to this SV.
 */
class AssignFollowUpCpBottomSheet : BottomSheetDialogFragment() {

    private val api by lazy { ApiService.create() }
    private val geoTrackApi by lazy { GeoTrackApi.create() }

    private var staff: List<StaffData> = emptyList()
    private var selectedStaffId: String? = null
    private var selectedDate: String? = null
    private var selectedTime: String? = null

    private var etStaff: AutoCompleteTextView? = null
    private var tvDate: TextView? = null
    private var tvTime: TextView? = null
    private var etAddress: EditText? = null
    private var etNotes: EditText? = null
    private var tvError: TextView? = null
    private var btnAssign: MaterialButton? = null

    private val siteVisitId: String get() = requireArguments().getString(ARG_SITE_VISIT_ID).orEmpty()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        root.addView(TextView(ctx).apply {
            text = "Assign follow-up CP"
            setTextColor(Color.parseColor("#1D2939"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(ctx).apply {
            text = "Creates a Follow-up CP for this client, linked to this site visit."
            setTextColor(Color.parseColor("#667085"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(4))
        })

        root.addView(label("Field staff *"))
        etStaff = AutoCompleteTextView(ctx).apply {
            hint = "Loading staff…"
            threshold = 1
            setOnItemClickListener { parent, _, position, _ ->
                val picked = parent.getItemAtPosition(position) as? String
                selectedStaffId = staff.firstOrNull { staffLabel(it) == picked }?.id
            }
        }
        root.addView(etStaff)

        root.addView(label("CP date *"))
        tvDate = pickerField("Choose date") { pickDate() }
        root.addView(tvDate)
        root.addView(label("Time"))
        tvTime = pickerField("Choose time (optional)") { pickTime() }
        root.addView(tvTime)

        root.addView(label("Visit address"))
        etAddress = EditText(ctx).apply {
            hint = "Client's address with pincode"
            setText(requireArguments().getString(ARG_ADDRESS).orEmpty())
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(etAddress)
        root.addView(TextView(ctx).apply {
            text = "Filled from the SV pickup address. Leave empty to use the client's saved address."
            setTextColor(Color.parseColor("#667085"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })

        root.addView(label("Notes"))
        etNotes = EditText(ctx).apply { hint = "Optional" }
        root.addView(etNotes)

        tvError = TextView(ctx).apply {
            setTextColor(Color.parseColor("#B42318"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(tvError)

        btnAssign = MaterialButton(ctx).apply {
            text = "Assign CP"
            isAllCaps = false
            setOnClickListener { submit() }
        }
        root.addView(btnAssign, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) })

        loadStaff()
        return ScrollView(ctx).apply { addView(root) }
    }

    private fun staffLabel(s: StaffData): String =
        listOfNotNull(s.name?.trim()?.takeIf { it.isNotBlank() }, s.employeeId?.takeIf { it.isNotBlank() })
            .joinToString(" · ")

    private fun loadStaff() {
        viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                api.getStaff(SessionManager(requireContext()).bearerToken, "active").staff
            }
            if (!isAdded) return@launch
            staff = result.getOrDefault(emptyList()).filter { !it.id.isNullOrBlank() }
            etStaff?.hint = if (staff.isEmpty()) "Could not load staff" else "Type a name"
            etStaff?.setAdapter(
                ArrayAdapter(
                    requireContext(),
                    android.R.layout.simple_dropdown_item_1line,
                    staff.map(::staffLabel),
                ),
            )
        }
    }

    private fun pickDate() {
        val now = Calendar.getInstance()
        DatePickerDialog(
            requireContext(),
            { _, year, month, day ->
                selectedDate = String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, day)
                tvDate?.text = String.format(Locale.US, "%02d/%02d/%04d", day, month + 1, year)
            },
            now.get(Calendar.YEAR),
            now.get(Calendar.MONTH),
            now.get(Calendar.DAY_OF_MONTH),
        ).apply { datePicker.minDate = now.timeInMillis - 1_000 }.show()
    }

    private fun pickTime() {
        val now = Calendar.getInstance()
        TimePickerDialog(
            requireContext(),
            { _, hour, minute ->
                selectedTime = String.format(Locale.US, "%02d:%02d", hour, minute)
                tvTime?.text = selectedTime
            },
            now.get(Calendar.HOUR_OF_DAY),
            now.get(Calendar.MINUTE),
            false,
        ).show()
    }

    private fun submit() {
        // A typed name that exactly matches one staff row counts as picked.
        if (selectedStaffId == null) {
            val typed = etStaff?.text?.toString()?.trim().orEmpty()
            selectedStaffId = staff.firstOrNull { staffLabel(it).equals(typed, ignoreCase = true) }?.id
        }
        val staffId = selectedStaffId ?: return showError("Choose the field staff from the list")
        val date = selectedDate ?: return showError("Choose the CP date")
        showError(null)
        btnAssign?.isEnabled = false
        btnAssign?.text = "Assigning…"
        viewLifecycleOwner.lifecycleScope.launch {
            val result = runCatching {
                geoTrackApi.assignSiteVisitFollowUpCp(
                    SessionManager(requireContext()).bearerToken,
                    AssignFollowUpCpRequest(
                        id = siteVisitId,
                        assignedStaffId = staffId,
                        scheduledDate = date,
                        scheduledTime = selectedTime,
                        notes = etNotes?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                        visitAddress = etAddress?.text?.toString()?.trim()?.takeIf { it.isNotBlank() },
                    ),
                )
            }
            if (!isAdded) return@launch
            val response = result.getOrNull()
            if (response?.success == true) {
                toastSafe("Follow-up CP assigned")
                setFragmentResult(RESULT_KEY, bundleOf(KEY_SITE_VISIT_ID to siteVisitId))
                dismissAllowingStateLoss()
                return@launch
            }
            btnAssign?.isEnabled = true
            btnAssign?.text = "Assign CP"
            showError(
                response?.error?.takeIf { it.isNotBlank() }
                    ?: result.exceptionOrNull()?.userMessage("Could not assign the CP. Try again.")
                    ?: "Could not assign the CP. Try again.",
            )
        }
    }

    private fun showError(message: String?) {
        tvError?.text = message.orEmpty()
        tvError?.visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun label(text: String) = TextView(requireContext()).apply {
        this.text = text
        setTextColor(Color.parseColor("#344054"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(14), 0, dp(4))
    }

    private fun pickerField(placeholder: String, onClick: () -> Unit) = TextView(requireContext()).apply {
        text = placeholder
        setTextColor(Color.parseColor("#1D2939"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(dp(4), dp(10), dp(4), dp(10))
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        const val RESULT_KEY = "sv_follow_up_cp_assigned"
        const val KEY_SITE_VISIT_ID = "siteVisitId"
        private const val ARG_SITE_VISIT_ID = "siteVisitId"
        private const val ARG_ADDRESS = "address"

        fun newInstance(siteVisitId: String, pickupAddress: String?) = AssignFollowUpCpBottomSheet().apply {
            arguments = bundleOf(ARG_SITE_VISIT_ID to siteVisitId, ARG_ADDRESS to pickupAddress)
        }
    }
}
