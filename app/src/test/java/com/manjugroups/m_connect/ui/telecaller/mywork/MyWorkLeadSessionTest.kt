package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.telecaller.mywork.*
import com.manjugroups.m_connect.telecaller.core.TelecallerCoreException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class MyWorkLeadSessionTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun before() = Dispatchers.setMain(dispatcher)
    @After fun after() = Dispatchers.resetMain()
    private fun identity(token: String, staff: String = "staff-a") = WorkSessionIdentity.create(token, staff, "https://example.test/")!!
    private fun data(name: String) = LeadTimelineData(TimelineLead("lead-1", contactName = name), emptyList(), 0)
    private class Source(var identity: WorkSessionIdentity) : MyWorkSource {
        var response: suspend () -> LeadTimelineData? = { null }
        var reads = 0
        override fun requiresSessionBinding() = true
        override fun sessionIdentity() = identity
        override fun forSession(identity: WorkSessionIdentity?): MyWorkSource = this
        override suspend fun mission(filters: WorkFilters, page: Int, nowMs: Long) = MissionPage()
        override suspend fun search(query: String, nowMs: Long) = emptyList<MissionItem>()
        override suspend fun timeline(leadId: String): LeadTimelineData? { reads++; return response() }
    }

    @Test fun lateOldOwnerSuccessCannotPaintNewOwner() = runTest(dispatcher) {
        val source = Source(identity("a"))
        val deferred = CompletableDeferred<LeadTimelineData>()
        source.response = { withContext(NonCancellable) { deferred.await() } }
        val vm = MyWorkLeadViewModel(source, "lead-1")
        vm.load(); runCurrent()
        source.identity = identity("b", "staff-b")
        vm.bindSession()
        deferred.complete(data("A")); advanceUntilIdle()
        assertNull(vm.state.value.data)
        assertEquals("Account changed. Open this customer again from My Work.", vm.state.value.error)
        assertEquals(1, source.reads)
        source.identity = identity("a-again")
        vm.load(); advanceUntilIdle()
        assertFalse(vm.canUsePane())
        assertTrue(vm.state.value.requiresReopen)
        assertEquals(1, source.reads)
    }

    @Test fun renewalRetainsOwnedDataButIgnoresOldFailure() = runTest(dispatcher) {
        val source = Source(identity("a"))
        source.response = { data("A") }
        val vm = MyWorkLeadViewModel(source, "lead-1")
        vm.load(); advanceUntilIdle()
        val deferred = CompletableDeferred<Unit>()
        source.response = { withContext(NonCancellable) { deferred.await() }; throw IllegalStateException("old failure") }
        vm.load(); runCurrent()
        source.identity = identity("renewed")
        vm.bindSession()
        deferred.complete(Unit); advanceUntilIdle()
        assertEquals("A", vm.state.value.data?.lead?.contactName)
        assertNull(vm.state.value.error)
    }

    @Test fun permissionDeniedClearsPreviouslyAuthorizedProfile() = runTest(dispatcher) {
        val source = Source(identity("a"))
        source.response = { data("A") }
        val vm = MyWorkLeadViewModel(source, "lead-1")
        vm.load(); advanceUntilIdle()
        source.response = { throw TelecallerCoreException.Core("FORBIDDEN: moved outside scope") }
        vm.load(); advanceUntilIdle()
        assertNull(vm.state.value.data)
        assertTrue(vm.state.value.notFound)
        assertFalse(vm.canUsePane())
        assertNotNull(vm.state.value.error)
    }

    // MMS: Airix's profile-editor cases (safe-save, deferred outcome behind the editor) are not
    // ported; MMS's Profile tab is read-only. The read-only profile parse is in LeadProfileTest.
    @Test fun readOnlyProfileRidesOnTheTimelineWithoutAnExtraRead() = runTest(dispatcher) {
        val id = "123e4567-e89b-42d3-a456-426614174000"
        val profile = LeadProfileSnapshot.parse(com.google.gson.JsonParser.parseString("""{"mainLead":{"coreLeadId":"$id","manualProfile":{"profession":"Engineer"}}}"""))!!
        val source = Source(identity("a"))
        source.response = { LeadTimelineData(TimelineLead(id, contactName = "Owned"), emptyList(), 0, profile = profile) }
        val vm = MyWorkLeadViewModel(source, id)
        vm.load(); advanceUntilIdle()
        assertEquals("Engineer", vm.state.value.data?.profile?.value("profession")?.text)
        assertTrue(vm.canUsePane())
        assertEquals(1, source.reads)
    }
}
