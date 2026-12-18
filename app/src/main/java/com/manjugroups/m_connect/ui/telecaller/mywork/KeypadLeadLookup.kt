package com.manjugroups.m_connect.ui.telecaller.mywork


import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.WorkSessionIdentity


data class KeypadMatchedLead(
    val coreLeadId: String,
    val name: String,
    val number: String,
    val assignedToStaffId: String? = null,
    val assignedToStaffName: String? = null,
)
enum class KeypadLookupStatus { IDLE, LOADING, FOUND, CHOOSE, NO_MATCH, UNAVAILABLE }

/** Consumes already-authorized mission rows only; this is not a phone-directory grant. */
object KeypadLeadMatcher {
    data class Result(val candidates: List<KeypadMatchedLead>, val status: KeypadLookupStatus)
    private data class Projection(val name: String?, val number: String?)

    fun canonicalNumber(raw: String?): String? {
        val parsed = DialerNumberInput.parse(raw) ?: return null
        return IndianDialNumber.normalize(parsed).filter { it in '0'..'9' }
            .takeIf { it.length in 10..15 }
    }

    fun match(rows: List<MissionItem>, draft: String): Result {
        val query = canonicalNumber(draft) ?: return Result(emptyList(), KeypadLookupStatus.UNAVAILABLE)
        val byCoreId = linkedMapOf<String, Projection>()
        val assignees = linkedMapOf<String, Pair<String?, String?>>()
        for (row in rows) {
            val id = row.coreLeadId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val projection = Projection(
                row.clientName?.trim()?.takeIf { it.isNotEmpty() },
                canonicalNumber(row.phone),
            )
            // Check all duplicates before filtering masked/invalid rows. A later
            // denial or different identity must not leave a permissive first card.
            val previous = byCoreId[id]
            if (previous != null && previous != projection) {
                return Result(emptyList(), KeypadLookupStatus.UNAVAILABLE)
            }
            byCoreId[id] = projection
            val staffId = row.assignedToStaffId?.trim()?.takeIf { it.isNotEmpty() }
            val staffName = row.agentName?.trim()?.takeIf { it.isNotEmpty() }
            if (staffId != null || staffName != null) {
                val prev = assignees[id]
                assignees[id] = (prev?.first ?: staffId) to (prev?.second ?: staffName)
            }
        }
        val candidates = byCoreId.mapNotNull { (id, row) ->
            val name = row.name ?: return@mapNotNull null
            val number = row.number?.takeIf { it == query } ?: return@mapNotNull null
            val assignee = assignees[id]
            KeypadMatchedLead(id, name, number, assignee?.first, assignee?.second)
        }
        val status = when (candidates.size) {
            0 -> KeypadLookupStatus.NO_MATCH
            1 -> KeypadLookupStatus.FOUND
            else -> KeypadLookupStatus.CHOOSE
        }
        return Result(candidates.toList(), status)
    }
}

/** Sheet-local receipts for the existing scoped read; grants no calling access. */
class KeypadLeadLookup {
    /** Reserve synchronously; the caller must not leave a manual-call gap during debounce. */
    fun updateInput(origin: Any, session: WorkSessionIdentity?, draft: String, allowed: Boolean): Receipt? {
        val number = KeypadLeadMatcher.canonicalNumber(draft)
        if (!allowed || session == null || number == null) { clear(); return null }
        val previous = current
        if (previous != null && previous.origin === origin && previous.session == session && previous.number == number) {
            if (currentDraft != draft) { currentDraft = draft; inputRevision++ }
            return null
        }
        clear()
        return begin(origin, session, draft)
    }

    suspend fun fetchAfterDelay(
        receipt: Receipt,
        source: () -> com.manjugroups.m_connect.telecaller.mywork.MyWorkSource,
        now: () -> Long,
        admitted: () -> Boolean,
        wait: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    ): List<MissionItem> {
        wait(450L)
        if (!admitted() || !loading || current !== receipt || generation != receipt.generation)
            throw kotlinx.coroutines.CancellationException("Lookup changed")
        return fetch(receipt, source(), now())
    }

    suspend fun fetch(receipt: Receipt, source: com.manjugroups.m_connect.telecaller.mywork.MyWorkSource, nowMs: Long): List<MissionItem> {
        if (!loading || current !== receipt || generation != receipt.generation) throw kotlinx.coroutines.CancellationException("Lookup changed")
        return source.forSession(receipt.session).searchForKeypad(receipt.number, nowMs,
            com.manjugroups.m_connect.telecaller.mywork.WorkFilters(selectedStaffId = receipt.session.staffId))
    }

    class Receipt internal constructor(
        internal val origin: Any,
        internal val session: WorkSessionIdentity,
        internal val draft: String,
        internal val number: String,
        internal val generation: Long,
    ) {
        override fun toString() = "KeypadLeadLookup.Receipt(redacted)"
    }

    class Selection internal constructor(
        val lead: KeypadMatchedLead,
        internal val receipt: Receipt,
        internal val inputRevision: Long,
    ) {
        override fun toString() = "KeypadLeadLookup.Selection(redacted)"
    }

    var candidates: List<KeypadMatchedLead> = emptyList(); private set
    var selected: KeypadMatchedLead? = null; private set
    var status = KeypadLookupStatus.IDLE; private set
    val loading: Boolean get() = status == KeypadLookupStatus.LOADING
    private var generation = 0L
    private var current: Receipt? = null
    private var currentDraft: String? = null
    private var inputRevision = 0L

    fun clear() {
        generation++
        current = null
        currentDraft = null
        inputRevision++
        candidates = emptyList()
        selected = null
        status = KeypadLookupStatus.IDLE
    }

    fun begin(origin: Any, session: WorkSessionIdentity?, draft: String): Receipt? {
        if (loading) return null
        val number = KeypadLeadMatcher.canonicalNumber(draft)
        clear()
        if (session == null || number == null) return null
        return Receipt(origin, session, draft, number, generation).also {
            current = it
            currentDraft = draft
            status = KeypadLookupStatus.LOADING
        }
    }

    fun complete(
        receipt: Receipt, origin: Any, session: WorkSessionIdentity?, draft: String, rows: List<MissionItem>,
    ): Boolean {
        if (!loading || !owns(receipt, origin, session, draft)) return false
        val result = KeypadLeadMatcher.match(rows, draft)
        candidates = result.candidates
        selected = result.candidates.singleOrNull()
        status = result.status
        return true
    }

    fun fail(receipt: Receipt, origin: Any, session: WorkSessionIdentity?, draft: String): Boolean {
        if (!loading || !owns(receipt, origin, session, draft)) return false
        candidates = emptyList()
        selected = null
        status = KeypadLookupStatus.UNAVAILABLE
        return true
    }

    fun select(coreLeadId: String, origin: Any, session: WorkSessionIdentity?, draft: String): Boolean {
        val receipt = current ?: return false
        if (status !in listOf(KeypadLookupStatus.CHOOSE, KeypadLookupStatus.FOUND) ||
            !owns(receipt, origin, session, draft)) return false
        val choice = candidates.singleOrNull { it.coreLeadId == coreLeadId } ?: return false
        selected = choice
        status = KeypadLookupStatus.FOUND
        return true
    }

    fun snapshot(origin: Any, session: WorkSessionIdentity?, draft: String): Selection? {
        val receipt = current ?: return null
        val lead = selected ?: return null
        if (status != KeypadLookupStatus.FOUND || !owns(receipt, origin, session, draft)) return null
        return Selection(lead, receipt, inputRevision)
    }

    fun acceptsSelection(selection: Selection, origin: Any, session: WorkSessionIdentity?, draft: String): Boolean =
        status == KeypadLookupStatus.FOUND && selected == selection.lead && inputRevision == selection.inputRevision &&
            owns(selection.receipt, origin, session, draft)

    private fun owns(receipt: Receipt, origin: Any, session: WorkSessionIdentity?, draft: String): Boolean =
        current === receipt && generation == receipt.generation && receipt.origin === origin &&
            session != null && session == receipt.session && draft == currentDraft &&
            KeypadLeadMatcher.canonicalNumber(draft) == receipt.number
}

/** Presentation only. Returning true requests one owned-history read on an explicit open. */
class KeypadPanelState {
    enum class Mode { KEYPAD, RECENTS }
    var mode = Mode.KEYPAD; private set
    val numberVisible: Boolean get() = mode == Mode.KEYPAD
    fun select(next: Mode): Boolean {
        val changed = next != mode
        mode = next
        return changed && next == Mode.RECENTS
    }
    fun reset() { mode = Mode.KEYPAD }
}
