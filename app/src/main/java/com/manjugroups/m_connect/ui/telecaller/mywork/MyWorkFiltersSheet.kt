package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.ui.common.Keyboard
import android.app.DatePickerDialog
import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.databinding.SheetMyWorkFiltersBinding
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import com.manjugroups.m_connect.telecaller.mywork.WORK_LEAD_STATUSES
import com.manjugroups.m_connect.telecaller.mywork.WORK_ORG_TYPES
import com.manjugroups.m_connect.telecaller.mywork.WORK_ORG_TYPE_ALL
import com.manjugroups.m_connect.telecaller.mywork.WORK_OUTCOMES
import com.manjugroups.m_connect.telecaller.mywork.WorkDatePreset
import com.manjugroups.m_connect.telecaller.mywork.WorkFilters
import com.manjugroups.m_connect.telecaller.mywork.WorkSort
import com.manjugroups.m_connect.telecaller.mywork.WorkStaffOption
import com.manjugroups.m_connect.telecaller.mywork.WorkStage
import com.manjugroups.m_connect.ui.common.SearchableOption
import com.manjugroups.m_connect.ui.common.SearchableSelectionDialog
import java.util.Calendar
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Single-choice chips built in code with the shared chip style. */
object ChoiceChips {
    fun <T : Any> fill(group: ChipGroup, options: List<Pair<T, String>>, selected: T?, onPick: (T) -> Unit) {
        group.removeAllViews()
        val themed = ContextThemeWrapper(group.context, R.style.Theme_Mconnect)
        options.forEach { (value, label) ->
            val chip = Chip(themed, null, com.google.android.material.R.attr.chipStyle).apply {
                setChipBackgroundColorResource(R.color.dialer_chip_bg)
                setTextAppearance(R.style.TextAppearance_Mconnect_Label)
                setTextColor(androidx.core.content.ContextCompat.getColorStateList(context, R.color.dialer_chip_text))
                chipStrokeWidth = 0f
                isCheckedIconVisible = false
                isCheckable = true
                text = label
                id = View.generateViewId()
                isChecked = value == selected
                setOnClickListener { onPick(value) }
            }
            group.addView(chip)
        }
    }
}

/** AX-276: the active-filter chips under the My Work search bar; x clears that one filter. */
object ActiveFilterChips {
    fun fill(group: ChipGroup, active: List<MyWorkFormat.ActiveFilter>, onClear: (MyWorkFormat.FilterKey) -> Unit) {
        group.removeAllViews()
        val themed = ContextThemeWrapper(group.context, R.style.Theme_Mconnect)
        active.forEach { filter ->
            val chip = Chip(themed, null, com.google.android.material.R.attr.chipStyle).apply {
                setChipBackgroundColorResource(R.color.dialer_chip_bg)
                setTextAppearance(R.style.TextAppearance_Mconnect_Label)
                setTextColor(androidx.core.content.ContextCompat.getColorStateList(context, R.color.dialer_chip_text))
                chipStrokeWidth = 0f
                isCheckable = false
                isCloseIconVisible = true
                closeIconTint = androidx.core.content.ContextCompat.getColorStateList(context, R.color.dialer_chip_text)
                closeIconContentDescription = "Clear ${filter.label}"
                text = filter.label
                id = View.generateViewId()
                setOnCloseIconClickListener { onClear(filter.key) }
            }
            group.addView(chip)
        }
    }
}

/**
 * AX-235: the My Work Filters sheet. Changes apply only on Apply.
 * AX-276: the Telecaller picker shows only when [canViewTeam] (core's answer
 * on the last My Work reply); its list comes from [loadStaff] (core-scoped),
 * read once when the sheet opens. Organization type uses [WORK_ORG_TYPES].
 */
class MyWorkFiltersSheet(
    private val context: Context,
    initial: WorkFilters,
    private val canViewTeam: Boolean = false,
    private val scope: CoroutineScope? = null,
    private val loadStaff: (suspend () -> List<WorkStaffOption>)? = null,
    private val loadDirectory: (suspend () -> com.manjugroups.m_connect.telecaller.mywork.WorkStaffDirectory?)? = null,
    private val loadOrganizations: (suspend () -> List<com.manjugroups.m_connect.telecaller.mywork.WorkOrgOption>)? = null,
    private val onApply: (WorkFilters) -> Unit,
) {
    var onDismiss: () -> Unit = {}
    private var draft = initial
    private val dialog = BottomSheetDialog(context)
    private val b = SheetMyWorkFiltersBinding.inflate(LayoutInflater.from(context))
    private var staffOptions: List<WorkStaffOption>? = null
    private var staffJob: Job? = null
    private var effectiveCanViewTeam = canViewTeam
    private var orgOptions: List<com.manjugroups.m_connect.telecaller.mywork.WorkOrgOption>? = null
    private var orgJob: Job? = null
    private var legacyOrganizations = false
    private var organizationsFailed = false
    /** The user tapped the picker before the list arrived: open it when it does. */
    private var openStaffWhenLoaded = false

    fun show() {
        dialog.setContentView(b.root)
        render()
        preloadStaff()
        preloadOrganizations()
        b.filterStaff.setOnClickListener { pickStaff() }
        b.filterOrgType.setOnClickListener {
            val options = orgOptions
            if (options == null) { preloadOrganizations(); return@setOnClickListener }
            SearchableSelectionDialog.show(
                context = context,
                title = "Organization type",
                options = options.map { SearchableOption(it.value, it.label, it.sublabel) },
            ) { code ->
                draft = draft.copy(organizationType = code.takeIf { it != WORK_ORG_TYPE_ALL }, organizationTypeLabel = options.firstOrNull { it.value == code }?.label)
                render()
            }
        }
        dialog.setOnDismissListener { staffJob?.cancel(); orgJob?.cancel(); onDismiss() }
        b.filterCustomStart.setOnClickListener { pickDay(draft.customStart) { draft = draft.copy(customStart = it); render() } }
        b.filterCustomEnd.setOnClickListener { pickDay(draft.customEnd ?: draft.customStart) { draft = draft.copy(customEnd = it); render() } }
        b.filterLeadStatus.setOnClickListener {
            SearchableSelectionDialog.show(
                context = context,
                title = "Lead status",
                options = WORK_LEAD_STATUSES.map { (v, l) -> SearchableOption(v, l) },
            ) { draft = draft.copy(leadStatus = it); render() }
        }
        b.filterOutcome.setOnClickListener {
            SearchableSelectionDialog.show(
                context = context,
                title = "Outcome saved",
                options = WORK_OUTCOMES.map { (v, l) -> SearchableOption(v, l) },
            ) { draft = draft.copy(outcome = it); render() }
        }
        b.btnFilterReset.setOnClickListener {
            draft = MyWorkFormat.clearAll(draft)
            render()
        }
        b.btnFilterApply.setOnClickListener {
            onApply(normalized(draft))
            dialog.dismiss()
        }
        dialog.show()
    }
    fun dismiss() { dialog.dismiss() }

    private fun showStaff(): Boolean = loadStaff != null && MyWorkFormat.showStaffPicker(effectiveCanViewTeam, draft)

    private fun preloadOrganizations() {
        if (orgJob?.isActive == true) return
        val loader = loadOrganizations ?: return
        b.filterOrgType.text = "Loading organization types…"
        orgJob = scope?.launch {
            orgOptions = null
            legacyOrganizations = false
            organizationsFailed = false
            try {
                orgOptions = com.manjugroups.m_connect.telecaller.mywork.WorkOrgCatalog.items(loader(), draft.organizationType, draft.organizationTypeLabel)
                render()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: com.manjugroups.m_connect.telecaller.mywork.CatalogueUnsupported) {
                legacyOrganizations = true
                orgOptions = com.manjugroups.m_connect.telecaller.mywork.WorkOrgCatalog.items(
                    WORK_ORG_TYPES.map { com.manjugroups.m_connect.telecaller.mywork.WorkOrgOption(it.first, it.second) },
                    draft.organizationType, draft.organizationTypeLabel)
                render()
            }
            catch (e: Exception) { orgOptions = null; organizationsFailed = true; render() }
        }
    }

    private fun preloadStaff() {
        val load = loadStaff ?: return
        val scope = scope ?: return
        if (staffJob?.isActive == true || staffOptions != null) return
        staffJob = scope.launch {
            try {
                loadDirectory?.invoke()?.let { directory ->
                    effectiveCanViewTeam = directory.canViewTeam
                    staffOptions = directory.staffOptions
                    render()
                    return@launch
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { /* Keep server mission metadata; never invent broader access. */ }
            val options = runCatching { load() }.getOrElse { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                emptyList()
            }
            // An empty answer (failure / no team) is not kept, so the next tap asks again.
            staffOptions = options.takeIf { it.isNotEmpty() }
            val open = openStaffWhenLoaded && dialog.isShowing
            openStaffWhenLoaded = false
            render()
            if (open) showStaffDialog(options)
        }
    }

    private fun pickStaff() {
        val options = staffOptions
        if (options != null) {
            showStaffDialog(options)
            return
        }
        openStaffWhenLoaded = true
        preloadStaff()
        render()
    }

    private fun showStaffDialog(options: List<WorkStaffOption>) {
        val all = SearchableOption<WorkStaffOption?>(null, ALL_TELECALLERS)
        val rows = listOf(all) + options.map { o ->
            SearchableOption<WorkStaffOption?>(o, o.name, o.sublabel, keywords = listOfNotNull(o.employeeId, o.designation).joinToString(" "))
        }
        SearchableSelectionDialog.show(
            context = context,
            title = "Telecaller",
            options = rows,
            emptyMessage = "No matching telecallers",
        ) { picked ->
            draft = draft.copy(selectedStaffId = picked?.staffId, selectedStaffName = picked?.name)
            render()
        }
    }

    private fun render() {
        b.filterStaffBlock.visibility = if (showStaff()) View.VISIBLE else View.GONE
        val staffLoading = staffOptions == null && openStaffWhenLoaded
        b.filterStaff.hint = if (staffLoading) "Loading telecallers…" else null
        b.filterStaff.text = when {
            staffLoading -> ""
            draft.selectedStaffId != null -> draft.selectedStaffName?.takeIf { it.isNotBlank() } ?: "One telecaller"
            else -> ALL_TELECALLERS
        }
        b.filterOrgType.text = orgOptions?.firstOrNull { it.value == (draft.organizationType ?: WORK_ORG_TYPE_ALL) }?.label ?: draft.organizationTypeLabel ?: MyWorkFormat.orgTypeLabel(draft.organizationType)
            ?: WORK_ORG_TYPES.first { it.first == WORK_ORG_TYPE_ALL }.second
        if (legacyOrganizations) b.filterOrgType.append(" · Standard options (older backend)")
        if (organizationsFailed) b.filterOrgType.text = "Organization types unavailable · Tap to retry"
        ChoiceChips.fill(b.filterDateGroup, WorkDatePreset.entries.map { it to it.label }, draft.datePreset) { preset ->
            val now = System.currentTimeMillis()
            draft = if (preset == WorkDatePreset.CUSTOM && draft.customStart == null) {
                draft.copy(datePreset = preset, customStart = MyWorkFormat.dayKey(now), customEnd = MyWorkFormat.dayKey(now))
            } else {
                draft.copy(datePreset = preset)
            }
            render()
        }
        b.filterCustomRow.visibility = if (draft.datePreset == WorkDatePreset.CUSTOM) View.VISIBLE else View.GONE
        b.filterCustomStart.text = draft.customStart?.let(::pretty) ?: ""
        b.filterCustomEnd.text = draft.customEnd?.let(::pretty) ?: ""
        ChoiceChips.fill(b.filterSortGroup, WorkSort.entries.map { it to it.label }, draft.sort) {
            draft = draft.copy(sort = it)
            render()
        }
        b.filterLeadStatus.text = WORK_LEAD_STATUSES.firstOrNull { it.first == draft.leadStatus }?.second ?: draft.leadStatus
        // MMS: the web My Work page has no saved-outcome or organisation-type filter.
        b.filterOutcomeBlock.visibility =
            if (com.manjugroups.m_connect.telecaller.mywork.MMS_SHOW_OUTCOME_FILTER && draft.stage == WorkStage.COMPLETED) View.VISIBLE else View.GONE
        b.filterOrgTypeBlock.visibility =
            if (com.manjugroups.m_connect.telecaller.mywork.MMS_SHOW_ORG_TYPE_FILTER) View.VISIBLE else View.GONE
        b.filterOutcome.text = WORK_OUTCOMES.firstOrNull { it.first == draft.outcome }?.second ?: draft.outcome
    }

    private fun pretty(dayKey: String): String {
        val c = MyWorkFormat.calendarOf(dayKey)
        return java.text.SimpleDateFormat("dd MMM yyyy", Locale.US).apply { timeZone = MyWorkFormat.IST }.format(c.time)
    }

    private fun pickDay(initial: String?, onPicked: (String) -> Unit) {
        val c = MyWorkFormat.calendarOf(initial)
        Keyboard.hide(b.root) // AX-266: close the keyboard before the picker opens
        DatePickerDialog(context, { _, y, m, d ->
            onPicked(String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d))
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).apply {
            datePicker.maxDate = System.currentTimeMillis()
        }.show()
    }

    private companion object {
        const val ALL_TELECALLERS = "All telecallers"
    }

    private fun normalized(f: WorkFilters): WorkFilters {
        if (f.datePreset != WorkDatePreset.CUSTOM) return f.copy(customStart = null, customEnd = null)
        val (s, e) = MyWorkFormat.dayRange(f, System.currentTimeMillis())
        return f.copy(customStart = s, customEnd = e)
    }
}
