package com.manjugroups.m_connect.ui.telecaller.mywork

import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.calls.CallDirection
import com.manjugroups.m_connect.calls.CallManager
import com.manjugroups.m_connect.calls.CallSnapshot
import com.manjugroups.m_connect.calls.LeadCallRequest
import com.manjugroups.m_connect.calls.MmsCallLauncher
import com.manjugroups.m_connect.databinding.SheetMyWorkKeypadBinding
import com.manjugroups.m_connect.telecaller.mywork.MyWorkReadContract
import com.manjugroups.m_connect.telecaller.mywork.WorkSessionIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The My Work embedded keypad + Recents (UI ported from Airix AX-295
 * MyWorkKeypadController).
 *
 * MMS differences: MMS calls go through its OWN app dialer, so there is no
 * line config, Available/Break presence or web-conflict refresh here. Call
 * hands the number (and the matched lead, if any) to [MmsCallLauncher], which
 * opens the existing MMS dialer with the number filled in; the agent presses
 * Call there. Recents come from the My-Work-only store ([MyWorkRecents]).
 */
class MyWorkKeypadController(
    private val host: Fragment,
    private val presentation: EmbeddedKeypadState,
    private val workSource: () -> com.manjugroups.m_connect.telecaller.mywork.MyWorkSource,
    private val launcher: MmsCallLauncher,
    private val onVisibility: (Boolean) -> Unit,
) {
    var draft: String = ""; private set
    private var dialog: BottomSheetDialog? = null
    private var ui: SheetMyWorkKeypadBinding? = null
    private var owner: String? = null
    private var ownerIdentity: WorkSessionIdentity? = null
    private var clearingActor = false
    private var paintingNumber = false
    private val leadLookup = KeypadLeadLookup()
    private val panel = KeypadPanelState()
    private val imeAdmission = KeypadImeAdmission()
    private var lookupJob: Job? = null
    private var configJob: Job? = null
    private var dialerConfig: com.manjugroups.m_connect.network.MobileDialerConfigResponse? = null
    private var agentStatus: String = CallManager.agentStatus ?: "unknown"
    private var pendingStatus: String? = null
    private var pendingStatusAt: Long = 0L

    private val bridgeListener: (com.manjugroups.m_connect.notifications.DialerEvent) -> Unit = { event ->
        host.activity?.runOnUiThread {
            when (event.type) {
                "ready", "agent:status" -> {
                    val next = (event.payload["agentStatus"] as? String)
                        ?: (event.payload["status"] as? String)
                    if (!next.isNullOrBlank()) {
                        agentStatus = next.lowercase()
                        if (pendingStatus == agentStatus) pendingStatus = null
                    }
                    render()
                }
                "phone:registered", "phone:unregistered", "phone:state", "phone:status", "phone:conflict", "session:conflict" -> render()
            }
        }
    }

    fun restoreDraft(value: String) { draft = value }

    fun show(prefill: String? = null) {
        if (dialog != null || !host.isAdded || presentation.modal != EmbeddedKeypadState.Modal.KEYPAD) return
        val actor = currentActor()?.takeIf { it.isNotBlank() } ?: return close()
        if (CallManager.state.value.isLive) { close(); return }
        owner = actor
        ownerIdentity = primaryIdentity()?.takeIf { it.rawActor == actor }
        clearLookup()
        panel.reset()
        prefill?.let { draft = DialerNumberInput.parse(it).orEmpty() }
        val b = SheetMyWorkKeypadBinding.inflate(LayoutInflater.from(host.requireContext()))
        ui = b
        applyPresentationPalette(b)
        dialog = BottomSheetDialog(host.requireContext()).also { sheet ->
            sheet.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            sheet.setContentView(b.root)
            // Full page: the sheet fills the screen and the keys are sized to the
            // height left above the Call footer, so nothing scrolls on short phones.
            b.root.layoutParams = b.root.layoutParams.apply { height = android.view.ViewGroup.LayoutParams.MATCH_PARENT }
            sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { container ->
                container.layoutParams = container.layoutParams.apply { height = android.view.ViewGroup.LayoutParams.MATCH_PARENT }
            }
            sheet.behavior.skipCollapsed = true
            sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
            sheet.setOnDismissListener {
                imeAdmission.retire(b)
                ViewCompat.setOnApplyWindowInsetsListener(b.root, null)
                b.keypadNumber.onFocusChangeListener = null
                b.keypadNumber.setOnTouchListener(null)
                clearLookup()
                configJob?.cancel(); configJob = null
                com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge.removeListener(bridgeListener)
                ui = null; dialog = null
                presentation.dismiss(EmbeddedKeypadState.Modal.KEYPAD)
                onVisibility(false)
            }
        }
        b.keypadClose.setOnClickListener { close() }
        b.keypadHide.setOnClickListener { close() }
        // Keep the standard editable field/action menu and hardware input, using
        // our keypad instead of opening a second system number pad.
        b.keypadNumber.showSoftInputOnFocus = false
        b.keypadNumber.setOnFocusChangeListener { _, focused -> if (focused) requestImeHide(b) }
        b.keypadNumber.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) requestImeHide(b)
            false // Preserve native caret, selection handles and the long-press action menu.
        }
        var imeVisible = false
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (visible && !imeVisible) requestImeHide(b)
            imeVisible = visible
            insets
        }
        b.keypadNumber.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(value: android.text.Editable?) {
                if (paintingNumber || ui !== b) return
                if (!numberEditingAllowed() || !panel.numberVisible) { render(); return }
                draft = value?.toString().orEmpty()
                scheduleLookup(b)
                render()
            }
        })
        b.keypadDelete.setOnClickListener { editNumber(b, KeypadNumberEdit::backspace) }
        b.keypadDelete.setOnLongClickListener { editNumber(b, KeypadNumberEdit::clear); true }
        b.keypadCall.setOnClickListener { placeCall() }
        b.keypadAvailable.setOnClickListener { switchPresence("available") }
        b.keypadBreak.setOnClickListener { switchPresence("break") }
        b.keypadModes.addOnButtonCheckedListener { _, checkedId, checked ->
            if (checked && ui === b) selectPanel(b, if (checkedId == b.keypadRecents.id) KeypadPanelState.Mode.RECENTS else KeypadPanelState.Mode.KEYPAD)
        }
        buildKeys(b)
        agentStatus = CallManager.agentStatus ?: agentStatus
        com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge.addListener(bridgeListener)
        loadDialerPresence()
        onVisibility(true)
        dialog?.show()
        requestImeHide(b)
        scheduleLookup(b)
        render()
    }

    private fun switchPresence(wanted: String) {
        if (dialerConfig?.configured != true) return
        pendingStatus = wanted
        pendingStatusAt = System.currentTimeMillis()
        com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge.setAgentStatus(wanted)
        render()
    }

    private fun loadDialerPresence() {
        val ctx = host.context ?: return
        val session = SessionManager(ctx)
        if (!session.isLoggedIn) return
        configJob?.cancel()
        configJob = host.viewLifecycleOwner.lifecycleScope.launch {
            val cfg = runCatching {
                com.manjugroups.m_connect.network.ApiService.create().getMobileDialerConfig(session.bearerToken)
            }.getOrNull()
            if (!host.isAdded || ui == null) return@launch
            dialerConfig = cfg
            if (cfg?.configured == true && !cfg.mapping?.token.isNullOrBlank()) {
                com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge.ensureLoaded(ctx, cfg)
                com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge.requestState()
            }
            render()
        }
    }

    fun close() {
        presentation.dismiss(EmbeddedKeypadState.Modal.KEYPAD)
        if (dialog != null) dialog?.dismiss() else onVisibility(false)
    }

    fun destroyView() { close(); clearLookup() }

    fun clearActor() {
        if (clearingActor) return
        clearingActor = true
        try {
            clearLookup()
            draft = ""; owner = null; ownerIdentity = null
            close()
        } finally { clearingActor = false }
    }

    /** Keep an owned draft across token renewal; a different staff clears it. */
    fun onPrimaryActorVisible(actor: String?) {
        val next = primaryIdentity()?.takeIf { it.rawActor == actor }
        if (owner == actor && ownerIdentity == next) return
        clearLookup()
        panel.reset()
        ui?.keypadRecentList?.let { it.removeAllViews(); it.tag = null }
        if (ownerIdentity != null && next?.sameOwner(ownerIdentity) != true) clearActor()
        owner = actor?.takeIf { next != null }; ownerIdentity = next
    }

    fun onHostHidden() {
        ui?.let { imeAdmission.retire(it) }
        clearLookup()
        panel.reset()
        ui?.keypadRecentList?.let { it.removeAllViews(); it.visibility = View.GONE }
        ui?.keypadRecentScroll?.visibility = View.GONE
    }

    fun onHostVisible() {
        ui?.let { requestImeHide(it); scheduleLookup(it); render() }
    }

    fun onCallState(snapshot: CallSnapshot) {
        if (snapshot.direction == CallDirection.INCOMING && snapshot.isLive) close()
        render()
    }

    private fun requestImeHide(origin: SheetMyWorkKeypadBinding) {
        val sheet = dialog ?: return
        val ticket = imeAdmission.request(origin, ui, presentation, currentActor(), sheet.isShowing) ?: return
        origin.root.post {
            imeAdmission.runOwned(ticket, ui, presentation, currentActor(), dialog === sheet && sheet.isShowing) {
                sheet.window?.let { WindowCompat.getInsetsController(it, origin.root).hide(WindowInsetsCompat.Type.ime()) }
                val token = origin.keypadNumber.windowToken ?: origin.root.windowToken
                if (token != null) {
                    val input = origin.root.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    input?.hideSoftInputFromWindow(token, 0)
                }
            }
        }
    }

    private fun currentActor() = if (host.isAdded) SessionManager(host.requireContext()).token else null

    private fun primaryIdentity(): WorkSessionIdentity? {
        if (!host.isAdded) return null
        val session = SessionManager(host.requireContext())
        return WorkSessionIdentity.create(session.token, session.staffId, com.manjugroups.m_connect.BuildConfig.BASE_URL)
    }

    private fun numberEditingAllowed() = ui != null &&
        currentActor() == owner && primaryIdentity() == ownerIdentity &&
        presentation.ownsView(presentation.viewReceipt(), owner)

    private fun editNumber(origin: SheetMyWorkKeypadBinding, edit: (KeypadEditState) -> KeypadEditState) {
        KeypadInputAdmission.withCurrentSheet(origin, ui) {
            if (!numberEditingAllowed() || !panel.numberVisible) return@withCurrentSheet
            val field = origin.keypadNumber
            val next = edit(KeypadEditState(field.text.toString(), field.selectionStart, field.selectionEnd))
            paintingNumber = true
            try {
                draft = next.text
                field.setText(next.text)
                field.setSelection(next.selectionStart, next.selectionEnd)
            } finally { paintingNumber = false }
            scheduleLookup(origin)
            render()
        }
    }

    private fun clearLookup() {
        lookupJob?.cancel(); lookupJob = null
        leadLookup.clear()
    }

    private fun selectPanel(b: SheetMyWorkKeypadBinding, mode: KeypadPanelState.Mode) {
        if (ui !== b || !numberEditingAllowed()) { render(); return }
        val read = panel.select(mode)
        if (!panel.numberVisible) {
            if (leadLookup.loading) clearLookup()
            if (read) renderRecents(b)
        } else {
            b.keypadRecentList.removeAllViews()
            b.keypadRecentList.tag = null
            scheduleLookup(b)
        }
        render()
    }

    private fun renderRecents(b: SheetMyWorkKeypadBinding) {
        val list = b.keypadRecentList
        val rows = MyWorkRecents.readCurrent()
        val receipt = Any()
        list.tag = receipt
        list.removeAllViews()
        fun label(text: String, primary: Boolean = false) = TextView(host.requireContext()).apply {
            this.text = text
            textSize = if (primary) 17f else 12f
            typeface = androidx.core.content.res.ResourcesCompat.getFont(context, if (primary) R.font.inter_medium else R.font.inter_regular)
            setTextColor(resolveColor(if (primary) R.attr.colorForegroundPrimary else R.attr.colorForegroundSecondary))
        }
        val validRows = rows?.take(8)?.mapNotNull { recent -> DialerNumberInput.parse(recent.number)?.let { it to recent } }
        if (validRows.isNullOrEmpty()) {
            list.addView(label(if (rows == null) "Recent calls unavailable" else "No recent calls").apply { setPadding(dp(12), dp(24), dp(12), dp(24)) })
            return
        }
        val formatter = java.text.SimpleDateFormat("dd MMM, h:mm a", java.util.Locale.getDefault())
        validRows.forEach { (number, recent) ->
            val row = LinearLayout(host.requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(72); setPadding(dp(12), dp(12), dp(12), dp(12))
                setBackgroundResource(android.R.drawable.list_selector_background)
                isFocusable = true; isClickable = true
                contentDescription = "Fill number $number, ${recent.status}"
            }
            row.addView(android.widget.ImageView(host.requireContext()).apply {
                setImageResource(if (recent.direction == "incoming") R.drawable.ic_dialer_call_in else R.drawable.ic_dialer_call_out)
                imageTintList = android.content.res.ColorStateList.valueOf(resolveColor(R.attr.colorForegroundSecondary))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
            row.addView(LinearLayout(host.requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(number, primary = true))
                addView(label("${formatter.format(java.util.Date(recent.startedAt))} · ${recent.status}"))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.setOnClickListener {
                if (ui === b && list.tag === receipt && panel.mode == KeypadPanelState.Mode.RECENTS && numberEditingAllowed()) {
                    draft = number
                    selectPanel(b, KeypadPanelState.Mode.KEYPAD)
                }
            }
            list.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    /** Lookup reads the viewer's own scoped work (searchMyMission), same gate as the App Library entry. */
    private fun lookupAllowed(): Boolean {
        if (!host.isAdded || !presentation.workAllowed || primaryIdentity() == null) return false
        val session = SessionManager(host.requireContext())
        return MyWorkReadContract.canOpen(session.isAdmin, session.iamPermissions)
    }

    private fun scheduleLookup(origin: SheetMyWorkKeypadBinding) {
        if (ui !== origin) return
        val allowed = panel.numberVisible && numberEditingAllowed() && lookupAllowed()
        val receipt = leadLookup.updateInput(origin, primaryIdentity(), draft, allowed)
        if (!leadLookup.loading) { lookupJob?.cancel(); lookupJob = null }
        if (receipt == null) return
        lookupJob?.cancel()
        val viewReceipt = presentation.viewReceipt()
        render()
        lookupJob = host.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val rows = leadLookup.fetchAfterDelay(receipt, workSource, System::currentTimeMillis, {
                    ui === origin && panel.numberVisible && lookupAllowed() && numberEditingAllowed() &&
                        presentation.ownsView(viewReceipt, currentActor())
                })
                if (ui !== origin) return@launch
                if (!lookupAllowed()) { clearLookup(); render(); return@launch }
                if (!presentation.ownsView(viewReceipt, currentActor())) return@launch
                if (leadLookup.complete(receipt, origin, primaryIdentity(), draft, rows)) render()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (ui === origin && presentation.ownsView(viewReceipt, currentActor()) &&
                    leadLookup.fail(receipt, origin, primaryIdentity(), draft)) render()
            }
        }
    }

    private fun renderLookup(b: SheetMyWorkKeypadBinding) {
        val allowed = lookupAllowed()
        val session = host.context?.let(::SessionManager)
        val selected = leadLookup.selected
        val otherAssignee = selected?.let {
            AssignedTelecallerGuard.otherAssignee(it.assignedToStaffId, it.assignedToStaffName, session?.staffId, session?.userName)
        }
        b.keypadMatchStatus.text = when {
            !allowed -> ""
            leadLookup.loading -> "Searching your work…"
            leadLookup.status == KeypadLookupStatus.FOUND -> {
                val name = selected?.name.orEmpty()
                if (otherAssignee != null) "$name · Assigned to $otherAssignee" else name
            }
            leadLookup.status == KeypadLookupStatus.CHOOSE -> "Choose a matching lead"
            leadLookup.status == KeypadLookupStatus.NO_MATCH -> "No matching lead in your work"
            leadLookup.status == KeypadLookupStatus.UNAVAILABLE -> "Lead lookup unavailable"
            else -> ""
        }
        b.keypadMatchStatus.setTextColor(
            resolveColor(if (otherAssignee != null) R.attr.colorWarning else R.attr.colorForegroundSecondary),
        )
        b.keypadMatchStatus.visibility = if (b.keypadMatchStatus.text.isNullOrBlank()) View.GONE else View.VISIBLE
        val choiceReceipt = Any()
        b.keypadMatches.tag = choiceReceipt
        b.keypadMatches.removeAllViews()
        if (allowed && leadLookup.candidates.size > 1) leadLookup.candidates.forEach { candidate ->
            val candidateOther = AssignedTelecallerGuard.otherAssignee(
                candidate.assignedToStaffId, candidate.assignedToStaffName, session?.staffId, session?.userName,
            )
            b.keypadMatches.addView(com.google.android.material.button.MaterialButton(host.requireContext(), null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = if (candidateOther != null) "${candidate.name} (Assigned to $candidateOther)" else candidate.name
                isSelected = candidate == leadLookup.selected
                setOnClickListener {
                    if (ui === b && b.keypadMatches.tag === choiceReceipt && numberEditingAllowed() && lookupAllowed() &&
                        leadLookup.select(candidate.coreLeadId, b, primaryIdentity(), draft)) render()
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        b.keypadMatches.visibility = if (b.keypadMatches.childCount == 0) View.GONE else View.VISIBLE
    }

    private fun placeCall() {
        if (!panel.numberVisible || !numberEditingAllowed()) return
        val origin = ui ?: return
        val number = DialerNumberInput.parse(draft) ?: return
        if (leadLookup.loading || leadLookup.status == KeypadLookupStatus.CHOOSE || CallManager.state.value.isLive) return
        val match = leadLookup.snapshot(origin, primaryIdentity(), draft)
        if (leadLookup.selected != null && (match == null || !lookupAllowed())) {
            clearLookup(); render(); return
        }
        val request = LeadCallRequest(
            leadId = match?.lead?.coreLeadId,
            knownPhone = IndianDialNumber.normalize(number),
            displayName = match?.lead?.name,
        )
        val ctx = host.context ?: return
        val session = SessionManager(ctx)
        val otherAssignee = match?.lead?.let {
            AssignedTelecallerGuard.otherAssignee(it.assignedToStaffId, it.assignedToStaffName, session.staffId, session.userName)
        }
        AssignedTelecallerGuard.confirmIfAssignedToOther(ctx, match?.lead?.name, otherAssignee) {
            draft = ""
            close()
            launcher.call(request)
        }
    }

    private fun render() {
        val b = ui ?: return
        if (clearingActor) return
        if (currentActor() != owner) {
            if (primaryIdentity()?.sameOwner(ownerIdentity) == true) onPrimaryActorVisible(currentActor()) else clearActor()
            return
        }
        val live = CallManager.state.value.isLive
        if (b.keypadNumber.text.toString() != draft) {
            paintingNumber = true
            try { b.keypadNumber.setText(draft); b.keypadNumber.setSelection(draft.length) }
            finally { paintingNumber = false }
        }
        b.keypadNumber.isEnabled = !live
        b.keypadNumber.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (draft.isEmpty()) 22f else 32f)
        b.keypadNumber.typeface = androidx.core.content.res.ResourcesCompat.getFont(host.requireContext(),
            if (draft.isEmpty()) R.font.inter_regular else R.font.inter_semibold)
        b.keypadEntry.visibility = if (panel.numberVisible) View.VISIBLE else View.GONE
        b.keypadRecentList.visibility = if (panel.numberVisible) View.GONE else View.VISIBLE
        b.keypadRecentScroll.visibility = b.keypadRecentList.visibility
        b.keypadCallControls.visibility = if (panel.numberVisible) View.VISIBLE else View.GONE
        val modeId = if (panel.numberVisible) b.keypadMode.id else b.keypadRecents.id
        if (b.keypadModes.checkedButtonId != modeId) b.keypadModes.check(modeId)
        b.keypadDelete.isEnabled = draft.isNotEmpty()
        val configured = dialerConfig?.configured == true
        val ready = com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge.isPhoneReady()
        val conflict = com.manjugroups.m_connect.notifications.ModernDialerWebViewBridge.isLineInUseElsewhere()
        if (pendingStatus != null && System.currentTimeMillis() - pendingStatusAt > 8_000L) pendingStatus = null
        val effectiveStatus = (pendingStatus ?: agentStatus).lowercase()
        b.keypadConnection.visibility = View.VISIBLE
        b.keypadConnection.text = when {
            dialerConfig == null -> "Checking…"
            !configured -> "Unavailable"
            conflict -> "In use on web"
            ready -> "Ready"
            else -> "Connecting…"
        }
        b.keypadPresence.visibility = if (configured) View.VISIBLE else View.GONE
        val isAvailable = effectiveStatus == "available"
        val isBreak = effectiveStatus == "break"
        b.keypadAvailable.isEnabled = configured && !live
        b.keypadBreak.isEnabled = configured && !live
        b.keypadAvailable.backgroundTintList = android.content.res.ColorStateList.valueOf(
            resolveColor(if (isAvailable) R.attr.colorSuccess else R.attr.colorSurfaceSecondary),
        )
        b.keypadAvailable.setTextColor(
            resolveColor(if (isAvailable) R.attr.colorForegroundInverse else R.attr.colorForegroundSecondary),
        )
        b.keypadBreak.backgroundTintList = android.content.res.ColorStateList.valueOf(
            resolveColor(if (isBreak) R.attr.colorWarning else R.attr.colorSurfaceSecondary),
        )
        b.keypadBreak.setTextColor(
            resolveColor(if (isBreak) R.attr.colorForegroundInverse else R.attr.colorForegroundSecondary),
        )
        b.keypadRefresh.visibility = View.GONE
        b.keypadStatus.text = when {
            live -> "A call is in progress. Finish it before calling another number."
            conflict -> "Your line is in use on the web dialer."
            configured && isBreak -> "You are on Break. Switch to Available to place or receive calls."
            configured && isAvailable -> "Mconnect line is Available."
            configured -> "Connecting your Mconnect line…"
            else -> "Call uses your Mconnect line once configured."
        }
        b.keypadCall.isEnabled = panel.numberVisible && !leadLookup.loading && leadLookup.status != KeypadLookupStatus.CHOOSE &&
            !live && DialerNumberInput.parse(draft) != null
        b.keypadCall.alpha = 1f // Disabled is a real neutral state, not a faded active color.
        renderLookup(b)
    }

    private fun applyPresentationPalette(b: SheetMyWorkKeypadBinding) {
        fun colors(state: Int, active: Int, inactive: Int) = android.content.res.ColorStateList(
            arrayOf(intArrayOf(state), intArrayOf()), intArrayOf(active, inactive))
        val modeText = colors(android.R.attr.state_checked, resolveColor(R.attr.colorButtonPrimary), resolveColor(R.attr.colorForegroundSecondary))
        val modeSurface = colors(android.R.attr.state_checked, resolveColor(R.attr.colorSurfacePrimary), resolveColor(R.attr.colorSurfaceSecondary))
        listOf(b.keypadMode, b.keypadRecents).forEach { button ->
            button.setTextColor(modeText)
            button.iconTint = modeText
            button.backgroundTintList = modeSurface
            button.strokeWidth = 0
            button.elevation = 0f
            button.stateListAnimator = null
        }
        b.keypadCall.backgroundTintList = colors(android.R.attr.state_enabled,
            resolveColor(R.attr.colorButtonPrimary), resolveColor(R.attr.colorSurfaceSecondary))
        b.keypadCall.imageTintList = colors(android.R.attr.state_enabled,
            resolveColor(R.attr.colorForegroundInverse), resolveColor(R.attr.colorForegroundMuted))
    }

    private fun buildKeys(origin: SheetMyWorkKeypadBinding) {
        val container = origin.keypadKeys
        val keys = listOf("1" to "", "2" to "ABC", "3" to "DEF", "4" to "GHI", "5" to "JKL", "6" to "MNO",
            "7" to "PQRS", "8" to "TUV", "9" to "WXYZ", "*" to "", "0" to "+", "#" to "")
        val views = mutableListOf<Triple<LinearLayout, TextView, TextView?>>()
        for (rowKeys in keys.chunked(3)) {
            val row = LinearLayout(host.requireContext()).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            rowKeys.forEach { (digit, letters) ->
                val slot = FrameLayout(host.requireContext()).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                val circle = LinearLayout(host.requireContext()).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                    contentDescription = "$digit $letters".trim()
                    isFocusable = true; isClickable = true
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.className = android.widget.Button::class.java.name
                        }
                    }
                    setBackgroundResource(R.drawable.bg_dialer_key_round)
                    setOnClickListener { editNumber(origin) { KeypadNumberEdit.replace(it, digit) } }
                }
                fun label(value: String, caption: Boolean) = TextView(host.requireContext()).apply {
                    text = value; gravity = Gravity.CENTER; includeFontPadding = false
                    typeface = androidx.core.content.res.ResourcesCompat.getFont(context, R.font.inter_regular)
                    setTextColor(resolveColor(if (caption) R.attr.colorForegroundSecondary else R.attr.colorForegroundPrimary))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                val digitView = label(digit, false)
                val captionView = if (letters.isEmpty()) null else label(letters, true)
                circle.addView(digitView)
                captionView?.let { circle.addView(it) }
                slot.addView(circle, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))
                row.addView(slot, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
                views += Triple(circle, digitView, captionView)
            }
            // Rows share the keys area equally; it is weighted to the space above the footer.
            container.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        var appliedSide = -1
        fun applyGeometry(width: Int, height: Int) {
            val geometry = KeypadKeyGeometry.metrics(width, height, host.resources.displayMetrics.density, host.resources.configuration.fontScale)
            if (geometry.sidePx == appliedSide) return
            appliedSide = geometry.sidePx
            views.forEach { (circle, digit, caption) ->
                circle.layoutParams = FrameLayout.LayoutParams(geometry.sidePx, geometry.sidePx, Gravity.CENTER)
                digit.setTextSize(TypedValue.COMPLEX_UNIT_PX, geometry.digitTextPx)
                caption?.setTextSize(TypedValue.COMPLEX_UNIT_PX, geometry.captionTextPx)
            }
        }
        applyGeometry((host.resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(1), 0)
        // Row heights come from the weights, not the circles, so resizing keys cannot loop.
        // Re-fit when the area changes (lead matches appear, rotation).
        container.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
            if (ui === origin && host.isAdded && right > left && bottom > top) {
                view.post { if (ui === origin && host.isAdded) applyGeometry(right - left, bottom - top) }
            }
        }
    }

    private fun dp(value: Int) = (host.resources.displayMetrics.density * value).toInt()
    private fun resolveColor(attr: Int): Int = TypedValue().also { host.requireContext().theme.resolveAttribute(attr, it, true) }.data
}
