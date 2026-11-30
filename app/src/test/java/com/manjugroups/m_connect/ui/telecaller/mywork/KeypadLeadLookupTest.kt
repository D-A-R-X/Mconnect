package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.KeypadSearchPayload
import com.manjugroups.m_connect.telecaller.mywork.WorkSessionIdentity
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.async

class KeypadLeadLookupTest {
    private val number = "9876543210"
    private fun session(token: String = "synthetic-a", staff: String = "staff-a", api: String = "https://airix.example/") =
        WorkSessionIdentity.create(token, staff, api)!!
    private fun row(id: String? = "core-a", name: String? = "Synthetic client", phone: String? = number) =
        MissionItem(id = "work-${id.orEmpty()}", kind = "followup", coreLeadId = id, clientName = name, phone = phone)

    @Test fun uniqueAuthorizedCoreIdentityIsSelectedAndIndiaPrefixesUseExistingNormalization() {
        val result = KeypadLeadMatcher.match(listOf(row(phone = "+91 98765 43210")), "0091 98765 43210")
        assertEquals(KeypadLookupStatus.FOUND, result.status)
        assertEquals(listOf(KeypadMatchedLead("core-a", "Synthetic client", number)), result.candidates)
    }

    @Test fun repeatedWorkCardsDeduplicateButDistinctCoreIdentitiesRequireChoice() {
        val repeated = KeypadLeadMatcher.match(listOf(row(), row(phone = "+91 98765 43210")), number)
        assertEquals(KeypadLookupStatus.FOUND, repeated.status)
        assertEquals(1, repeated.candidates.size)
        val distinct = KeypadLeadMatcher.match(listOf(row(), row(id = "core-b", name = "Second synthetic client")), number)
        assertEquals(KeypadLookupStatus.CHOOSE, distinct.status)
        assertEquals(listOf("core-a", "core-b"), distinct.candidates.map { it.coreLeadId })
    }

    @Test fun conflictingDuplicateNamesPhonesOrMaskedDuplicatesAreUnavailable() {
        for (other in listOf(row(name = "Conflicting synthetic name"), row(phone = "9123456780"), row(phone = "98******10"), row(name = " "))) {
            val result = KeypadLeadMatcher.match(listOf(row(), other), number)
            assertEquals(KeypadLookupStatus.UNAVAILABLE, result.status)
            assertTrue(result.candidates.isEmpty())
        }
    }

    @Test fun maskedLeadlessBlankAndBadPhoneRowsNeverBecomeClients() {
        val result = KeypadLeadMatcher.match(listOf(row(id = null), row(id = " "), row(id = "blank-name", name = " "),
            row(id = "masked", phone = "98******10"), row(id = "short", phone = "123456789")), number)
        assertEquals(KeypadLookupStatus.NO_MATCH, result.status)
        assertTrue(result.candidates.isEmpty())
        assertEquals(KeypadLookupStatus.NO_MATCH, KeypadLeadMatcher.match(emptyList(), number).status)
    }

    @Test fun aForeignPrefixDoesNotMatchBySubstringOrLastTenDigits() {
        assertEquals(KeypadLookupStatus.NO_MATCH, KeypadLeadMatcher.match(listOf(row(phone = "+44 9876543210")), number).status)
        assertEquals(KeypadLookupStatus.NO_MATCH, KeypadLeadMatcher.match(listOf(row()), "+44 9876543210").status)
    }

    @Test fun validCurrentReceiptCompletesOnceAndSelectionCarriesOriginalOwner() {
        val lookup = KeypadLeadLookup(); val origin = Any(); val owner = session()
        val receipt = lookup.begin(origin, owner, number)!!
        assertTrue(lookup.loading)
        assertNull(lookup.begin(origin, owner, number))
        assertTrue(lookup.complete(receipt, origin, owner, number, listOf(row())))
        assertFalse(lookup.loading)
        assertEquals(KeypadLookupStatus.FOUND, lookup.status)
        assertEquals("core-a", lookup.selected?.coreLeadId)
        val selection = lookup.snapshot(origin, owner, number)!!
        assertTrue(lookup.acceptsSelection(selection, origin, owner, number))
        assertFalse(lookup.complete(receipt, origin, owner, number, emptyList()))
        assertFalse(lookup.fail(receipt, origin, owner, number))
    }

    @Test fun ambiguityRequiresDeliberateExactCoreIdSelection() {
        val lookup = KeypadLeadLookup(); val origin = Any(); val owner = session()
        val receipt = lookup.begin(origin, owner, number)!!
        assertTrue(lookup.complete(receipt, origin, owner, number, listOf(row(), row(id = "core-b"))))
        assertNull(lookup.selected); assertNull(lookup.snapshot(origin, owner, number))
        assertFalse(lookup.select("unknown", origin, owner, number))
        assertTrue(lookup.select("core-b", origin, owner, number))
        assertEquals("core-b", lookup.snapshot(origin, owner, number)?.lead?.coreLeadId)
    }

    @Test fun lateCompletionAndFailureCannotPaintAnotherActorTokenHostSheetOrDraft() {
        val owner = session()
        for (change in listOf("actor", "token", "host", "sheet", "number", "format")) {
            val lookup = KeypadLeadLookup(); val origin = Any()
            val receipt = lookup.begin(origin, owner, number)!!
            val current = when (change) {
                "actor" -> session(staff = "staff-b")
                "token" -> session(token = "synthetic-renewed")
                "host" -> session(api = "https://other.example/")
                else -> owner
            }
            val sheet = if (change == "sheet") Any() else origin
            val draft = when (change) { "number" -> "9123456780"; "format" -> "+91 98765 43210"; else -> number }
            assertFalse(change, lookup.complete(receipt, sheet, current, draft, listOf(row())))
            assertFalse(change, lookup.fail(receipt, sheet, current, draft))
            assertEquals(KeypadLookupStatus.LOADING, lookup.status)
            assertTrue(lookup.candidates.isEmpty()); assertNull(lookup.selected)
        }
    }

    @Test fun clearRetiresOldReceiptAndAnOldSelectedSnapshotCannotReturnAfterEditing() {
        val lookup = KeypadLeadLookup(); val origin = Any(); val owner = session()
        val old = lookup.begin(origin, owner, number)!!
        assertTrue(lookup.complete(old, origin, owner, number, listOf(row())))
        val selected = lookup.snapshot(origin, owner, number)!!
        assertNull(lookup.snapshot(origin, owner, "9123456780"))
        assertFalse(lookup.acceptsSelection(selected, origin, owner, "+91 98765 43210"))
        lookup.clear()
        assertEquals(KeypadLookupStatus.IDLE, lookup.status)
        assertFalse(lookup.complete(old, origin, owner, number, listOf(row())))
        assertFalse(lookup.acceptsSelection(selected, origin, owner, number))
        val fresh = lookup.begin(origin, owner, number)!!
        assertFalse(lookup.fail(old, origin, owner, number))
        assertTrue(lookup.complete(fresh, origin, owner, number, listOf(row())))
        assertFalse(lookup.acceptsSelection(selected, origin, owner, number))
    }

    @Test fun selectedReceiptRejectsChangedSessionSheetAndNumberWhileNewRenewedOperationWorks() {
        val lookup = KeypadLeadLookup(); val origin = Any(); val owner = session()
        val receipt = lookup.begin(origin, owner, number)!!
        lookup.complete(receipt, origin, owner, number, listOf(row()))
        val selection = lookup.snapshot(origin, owner, number)!!
        for (changed in listOf(null, session(staff = "staff-b"), session(token = "synthetic-renewed"), session(api = "https://other.example/"))) {
            assertFalse(lookup.acceptsSelection(selection, origin, changed, number))
            assertNull(lookup.snapshot(origin, changed, number))
            assertFalse(lookup.select("core-a", origin, changed, number))
        }
        assertFalse(lookup.acceptsSelection(selection, Any(), owner, number))
        assertFalse(lookup.acceptsSelection(selection, origin, owner, "9123456780"))
        lookup.clear()
        val renewed = session(token = "synthetic-renewed")
        val next = lookup.begin(origin, renewed, number)!!
        assertTrue(lookup.complete(next, origin, renewed, number, listOf(row())))
        assertNotNull(lookup.snapshot(origin, renewed, number))
        assertFalse(lookup.acceptsSelection(selection, origin, renewed, number))
    }

    @Test fun unavailableIsDistinctFromValidEmptyAndUnknownOwnerNeverBegins() {
        val lookup = KeypadLeadLookup(); val origin = Any(); val owner = session()
        assertNull(lookup.begin(origin, null, number))
        assertNull(lookup.begin(origin, owner, "123456"))
        val receipt = lookup.begin(origin, owner, number)!!
        assertTrue(lookup.fail(receipt, origin, owner, number))
        assertEquals(KeypadLookupStatus.UNAVAILABLE, lookup.status)
        assertNull(lookup.snapshot(origin, owner, number))
        val next = lookup.begin(origin, owner, number)!!
        assertTrue(lookup.complete(next, origin, owner, number, emptyList()))
        assertEquals(KeypadLookupStatus.NO_MATCH, lookup.status)
    }

    @Test fun actualKeypadPayloadDecoderRejectsMalformedShapesAndIdentifiers() {
        val invalid = listOf(
            "null", "{}", "42", "false", "[null]", "[42]", "[[]]", "[{}]",
            """[{"id":null}]""", """[{"id":" "}]""", """[{"id":42}]""", """[{"id":true}]""",
            """[{"id":"synthetic-valid"},{"id":false}]""",
        )
        for (json in invalid) assertPayloadUnavailable(json)
        try {
            KeypadSearchPayload.decode(null)
            fail("Missing response must be unavailable")
        } catch (_: IllegalStateException) { /* Expected production decoder denial. */ }
    }

    @Test fun actualKeypadPayloadDecoderRequiresStrictOptionalProjectionStrings() {
        for (key in listOf("coreLeadId", "clientName", "phone")) {
            for (value in listOf("{}", "[]", "42", "true")) {
                assertPayloadUnavailable("""[{"id":"synthetic-row","$key":$value}]""")
            }
        }
    }

    @Test fun actualKeypadPayloadDecoderDistinguishesValidEmptyAndUnmatchedRows() {
        assertTrue(KeypadSearchPayload.decode(com.google.gson.JsonParser.parseString("[]")).isEmpty())
        val rows = KeypadSearchPayload.decode(com.google.gson.JsonParser.parseString(
            """[{"id":"synthetic-missing"},{"id":"synthetic-null","coreLeadId":null,"clientName":null,"phone":null}]"""))
        assertEquals(2, rows.size)
        assertEquals(listOf("synthetic-missing", "synthetic-null"), rows.map { it.id })
        assertEquals(KeypadLookupStatus.NO_MATCH, KeypadLeadMatcher.match(rows, number).status)
        val valid = KeypadSearchPayload.decode(com.google.gson.JsonParser.parseString(
            """[{"id":"synthetic-work","coreLeadId":"core-a","clientName":"Synthetic client","phone":"9876543210"}]"""))
        assertEquals(1, valid.size)
        assertEquals(KeypadLookupStatus.FOUND, KeypadLeadMatcher.match(valid, number).status)
    }

    @Test fun coordinatorRequiresExplicitBeginAndCoalescesPendingRequestAdmission() {
        val lookup = KeypadLeadLookup(); val origin = Any(); val owner = session()
        var requests = 0
        fun explicitLookup(): KeypadLeadLookup.Receipt? = lookup.begin(origin, owner, number)?.also { requests++ }
        assertNull(lookup.snapshot(origin, owner, number)); lookup.clear()
        assertEquals(0, requests)
        val first = explicitLookup()!!
        assertNull(explicitLookup()); assertEquals(1, requests)
        lookup.clear()
        assertEquals(1, requests)
        assertFalse(lookup.complete(first, origin, owner, number, listOf(row())))
        val next = explicitLookup()!!
        assertEquals(2, requests)
        assertTrue(lookup.fail(next, origin, owner, number))
        assertNull(lookup.selected); assertTrue(lookup.candidates.isEmpty())
    }

    @Test fun actualFetchSeamPinsTheViewerAndMakesOnlyTheExplicitSearchRequest() = kotlinx.coroutines.runBlocking {
        val lookup = KeypadLeadLookup()
        val origin = Any()
        val owner = session()
        var requests = 0
        var boundOwner: WorkSessionIdentity? = null
        var payload: Map<String, Any?>? = null
        val source = object : com.manjugroups.m_connect.telecaller.mywork.MyWorkSource {
            override suspend fun timeline(leadId: String): com.manjugroups.m_connect.telecaller.mywork.LeadTimelineData? =
                throw AssertionError("Lookup must not load a timeline")
            override fun forSession(identity: WorkSessionIdentity?): com.manjugroups.m_connect.telecaller.mywork.MyWorkSource {
                boundOwner = identity; return this
            }
            override suspend fun mission(filters: com.manjugroups.m_connect.telecaller.mywork.WorkFilters, page: Int, nowMs: Long): com.manjugroups.m_connect.telecaller.mywork.MissionPage =
                throw AssertionError("Lookup must not load a queue")
            override suspend fun search(query: String, nowMs: Long): List<MissionItem> =
                throw AssertionError("Lookup must use its strict scoped adapter")
            override suspend fun searchForKeypad(query: String, nowMs: Long, filters: com.manjugroups.m_connect.telecaller.mywork.WorkFilters): List<MissionItem> {
                requests++
                payload = com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat.searchRequest(query, nowMs, filters)
                return listOf(row())
            }
        }
        assertEquals(0, requests)
        val receipt = lookup.begin(origin, owner, "+91 98765 43210")!!
        assertNull(lookup.begin(origin, owner, number))
        val rows = lookup.fetch(receipt, source, 42L)
        assertEquals(1, requests)
        assertEquals(owner, boundOwner)
        assertEquals(mapOf("now" to 42L, "query" to number, "limit" to 50, "selectedStaffId" to owner.staffId), payload)
        assertTrue(lookup.complete(receipt, origin, owner, "+91 98765 43210", rows))
        assertNotNull(lookup.snapshot(origin, owner, "+91 98765 43210"))
        lookup.clear()
        try { lookup.fetch(receipt, source, 43L); fail("Retired lookup cannot issue another read") }
        catch (_: kotlinx.coroutines.CancellationException) { }
        assertEquals(1, requests)
    }

    @Test fun automaticInputReservesBeforeDelayAndIncompleteInputNeverStarts() {
        val lookup = KeypadLeadLookup(); val sheet = Any(); val actor = session()
        assertNull(lookup.updateInput(sheet, actor, "98765", allowed = true))
        val request = lookup.updateInput(sheet, actor, number, allowed = true)!!
        assertTrue(lookup.loading)
        assertNull(lookup.updateInput(sheet, actor, "+91 98765 43210", allowed = true))
        assertTrue(lookup.loading)
        lookup.updateInput(sheet, actor, "987", allowed = true)
        assertFalse(lookup.complete(request, sheet, actor, number, listOf(row())))
        assertFalse(lookup.loading)
        assertNull(lookup.updateInput(sheet, actor, number, allowed = false))
    }

    @Test fun retainedValidManualDraftOnVisibleOpenStartsOnceButHiddenPurposeAndCallOnlyDoNot() {
        val lookup = KeypadLeadLookup(); val actor = session(); val sheet = Any()
        for (draft in listOf("", "98765", "98******10")) assertNull(lookup.updateInput(sheet, actor, draft, allowed = true))
        // Production combines visible/work IAM/purpose checks into allowed before calling this seam.
        assertNull(lookup.updateInput(sheet, actor, number, allowed = false))
        assertNotNull(lookup.updateInput(sheet, actor, number, allowed = true))
        assertTrue(lookup.loading)
        assertNull(lookup.updateInput(sheet, actor, number, allowed = true))
        lookup.clear()
        assertNotNull(lookup.updateInput(Any(), actor, number, allowed = true))
    }

    @Test fun actualDebouncedFetchWaits450msThenMakesOneScopedRead() = kotlinx.coroutines.runBlocking {
        val lookup = KeypadLeadLookup(); val sheet = Any(); val actor = session()
        val receipt = lookup.updateInput(sheet, actor, number, allowed = true)!!
        var requests = 0; var delayMs = 0L
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val task = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            lookup.fetchAfterDelay(receipt, { lookupSource { requests++ } }, { 42L }, { true }) {
                delayMs = it; gate.await()
            }
        }
        assertEquals(450L, delayMs); assertEquals(0, requests); assertTrue(lookup.loading)
        assertNull(lookup.updateInput(sheet, actor, "0091 98765 43210", allowed = true))
        gate.complete(Unit)
        val rows = task.await()
        assertEquals(1, requests)
        assertTrue(lookup.complete(receipt, sheet, actor, "0091 98765 43210", rows))
    }

    @Test fun retiredOrUnauthorizedDelayCannotReadEvenWithNoncooperativeWait() = kotlinx.coroutines.runBlocking {
        for (clear in listOf(true, false)) {
            val lookup = KeypadLeadLookup(); val sheet = Any(); val actor = session()
            val receipt = lookup.updateInput(sheet, actor, number, allowed = true)!!
            var requests = 0
            try {
                lookup.fetchAfterDelay(receipt, { lookupSource { requests++ } }, { 42L }, { clear }) {
                    if (clear) lookup.clear()
                }
                fail("Retired or disallowed work must not read")
            } catch (_: kotlinx.coroutines.CancellationException) { }
            assertEquals(0, requests)
        }
    }

    @Test fun oldActorReturnAndRetiredSheetDelayCannotIssueAnyRead() = kotlinx.coroutines.runBlocking {
        for (newSheet in listOf(false, true)) {
            val lookup = KeypadLeadLookup(); val sheet = Any(); val actor = session()
            val receipt = lookup.updateInput(sheet, actor, number, allowed = true)!!
            var requests = 0
            try {
                lookup.fetchAfterDelay(receipt, { lookupSource { requests++ } }, { 42L }, { true }) {
                    lookup.updateInput(sheet, session("b", "staff-b"), number, allowed = true)
                    lookup.updateInput(if (newSheet) Any() else sheet, actor, number, allowed = true)
                }
                fail("An old actor or sheet request cannot resume")
            } catch (_: kotlinx.coroutines.CancellationException) { }
            assertEquals(0, requests)
        }
    }

    @Test fun formattingRebindsCompletedProjectionButNeverAnOldPreparedSelection() {
        val lookup = KeypadLeadLookup(); val sheet = Any(); val actor = session()
        val receipt = lookup.updateInput(sheet, actor, number, allowed = true)!!
        assertTrue(lookup.complete(receipt, sheet, actor, number, listOf(row())))
        val oldSelection = lookup.snapshot(sheet, actor, number)!!
        assertNull(lookup.updateInput(sheet, actor, "+91 98765 43210", allowed = true))
        assertEquals("Synthetic client", lookup.selected?.name)
        assertFalse(lookup.acceptsSelection(oldSelection, sheet, actor, "+91 98765 43210"))
        assertNotNull(lookup.snapshot(sheet, actor, "+91 98765 43210"))
        assertNull(lookup.updateInput(sheet, actor, number, allowed = true))
        assertFalse(lookup.acceptsSelection(oldSelection, sheet, actor, number))
    }

    @Test fun unchangedErrorsDoNotLoopAndActorOrSheetReturnNeverRevivesOldRequest() {
        val lookup = KeypadLeadLookup(); val sheet = Any(); val actor = session()
        val old = lookup.updateInput(sheet, actor, number, allowed = true)!!
        assertTrue(lookup.fail(old, sheet, actor, number))
        assertNull(lookup.updateInput(sheet, actor, number, allowed = true))
        val b = lookup.updateInput(sheet, session("token-b", "staff-b"), number, allowed = true)!!
        val a = lookup.updateInput(sheet, actor, number, allowed = true)!!
        assertFalse(lookup.complete(old, sheet, actor, number, listOf(row())))
        assertFalse(lookup.complete(b, sheet, actor, number, listOf(row())))
        assertTrue(lookup.complete(a, sheet, actor, number, listOf(row())))
        val otherSheet = Any()
        assertNotNull(lookup.updateInput(otherSheet, actor, number, allowed = true))
        assertFalse(lookup.complete(a, otherSheet, actor, number, listOf(row())))
    }

    @Test fun recentsModeReadsOnlyOnExplicitTransitionAndNeverAuthorizesCalling() {
        val panel = KeypadPanelState(); var reads = 0
        assertTrue(panel.numberVisible)
        if (panel.select(KeypadPanelState.Mode.KEYPAD)) reads++
        assertEquals(0, reads)
        if (panel.select(KeypadPanelState.Mode.RECENTS)) reads++
        assertEquals(1, reads); assertFalse(panel.numberVisible)
        if (panel.select(KeypadPanelState.Mode.RECENTS)) reads++
        assertEquals(1, reads)
        if (panel.select(KeypadPanelState.Mode.KEYPAD)) reads++
        assertEquals(1, reads); assertTrue(panel.numberVisible)
        panel.reset(); assertTrue(panel.numberVisible)
    }

    private fun lookupSource(read: () -> Unit) = object : com.manjugroups.m_connect.telecaller.mywork.MyWorkSource {
        override suspend fun timeline(leadId: String): com.manjugroups.m_connect.telecaller.mywork.LeadTimelineData? =
            throw AssertionError("No timeline read")
        override suspend fun mission(filters: com.manjugroups.m_connect.telecaller.mywork.WorkFilters, page: Int, nowMs: Long): com.manjugroups.m_connect.telecaller.mywork.MissionPage =
            throw AssertionError("No queue read")
        override suspend fun search(query: String, nowMs: Long): List<MissionItem> = throw AssertionError("Strict search only")
        override suspend fun searchForKeypad(query: String, nowMs: Long, filters: com.manjugroups.m_connect.telecaller.mywork.WorkFilters): List<MissionItem> {
            read(); return listOf(row())
        }
    }

    private fun assertPayloadUnavailable(json: String) {
        try {
            KeypadSearchPayload.decode(com.google.gson.JsonParser.parseString(json))
            fail("Malformed response must be unavailable")
        } catch (_: IllegalStateException) { /* Expected production decoder denial. */ }
    }
}
