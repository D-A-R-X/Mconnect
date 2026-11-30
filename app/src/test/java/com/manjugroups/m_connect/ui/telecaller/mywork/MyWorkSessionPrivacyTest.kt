package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.telecaller.dashboard.DayStats
import com.manjugroups.m_connect.telecaller.mywork.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MyWorkSessionPrivacyTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()
    private fun owner(token: String = "actor-a", staff: String = "staff-a", host: String = "https://api.test") =
        WorkSessionIdentity.create(token, staff, host)!!
    private fun page(id: String) = MissionPage(items = listOf(MissionItem(id = id, kind = "followup")), totalPages = 1)
    private fun day(n: Int) = DayStats(n, 0, 0, 0, 0, 0, 0, 0)

    private class Storage : MyWorkCacheStorage {
        val values = linkedMapOf<String, String>()
        val reads = mutableListOf<String>(); val writes = mutableListOf<String>()
        var onRead: (() -> Unit)? = null
        override fun read(key: String): String? { reads += key; val value = values[key]; onRead?.invoke(); return value }
        override fun write(key: String, value: String) { writes += key; values[key] = value }
    }

    private class Source(var identity: WorkSessionIdentity?) : MyWorkSource {
        data class MissionRequest(val identity: WorkSessionIdentity, val filters: WorkFilters, val page: Int)
        data class SearchRequest(val identity: WorkSessionIdentity, val query: String, val filters: WorkFilters?)
        val missions = mutableListOf<MissionRequest>(); val searches = mutableListOf<SearchRequest>()
        val days = mutableListOf<WorkSessionIdentity>(); var directories = 0
        var beforeDispatch: (() -> Unit)? = null
        var missionBody: suspend (MissionRequest) -> MissionPage = { MissionPage(totalPages = 1) }
        var searchBody: suspend (SearchRequest) -> List<MissionItem> = { emptyList() }
        var dayBody: suspend (WorkSessionIdentity) -> DayStats? = { null }
        var directoryBody: suspend () -> WorkStaffDirectory? = { null }
        override fun requiresSessionBinding() = true
        override fun sessionIdentity() = identity
        override fun forSession(identity: WorkSessionIdentity?): MyWorkSource {
            val captured = identity ?: throw CancellationException("No session")
            beforeDispatch?.also { beforeDispatch = null }?.invoke()
            fun admitted() { if (this.identity != captured) throw CancellationException("Actor changed before send") }
            return object : MyWorkSource by this {
                override suspend fun mission(filters: WorkFilters, page: Int, nowMs: Long): MissionPage {
                    admitted(); val request = MissionRequest(captured, filters, page); missions += request
                    return missionBody(request)
                }
                override suspend fun search(query: String, nowMs: Long): List<MissionItem> {
                    admitted(); val request = SearchRequest(captured, query, null); searches += request
                    return searchBody(request)
                }
                override suspend fun search(query: String, nowMs: Long, filters: WorkFilters): List<MissionItem> {
                    admitted(); val request = SearchRequest(captured, query, filters); searches += request
                    return searchBody(request)
                }
                override suspend fun dayStats(nowMs: Long): DayStats? { admitted(); days += captured; return dayBody(captured) }
                override suspend fun staffDirectory(): WorkStaffDirectory? { admitted(); directories++; return directoryBody() }
            }
        }
        override suspend fun mission(filters: WorkFilters, page: Int, nowMs: Long): MissionPage = error("Unscoped request")
        override suspend fun search(query: String, nowMs: Long): List<MissionItem> = error("Unscoped search")
        override suspend fun timeline(leadId: String): LeadTimelineData? = null
    }

    @Test fun oldMissionAndDayCannotPaintOrWriteNewOwnersCache() = runTest(dispatcher) {
        val a = owner(); val b = owner("actor-b", "staff-b")
        val source = Source(a); val storage = Storage()
        val oldPage = CompletableDeferred<MissionPage>(); val oldDay = CompletableDeferred<DayStats?>()
        source.missionBody = { if (it.identity == a) withContext(NonCancellable) { oldPage.await() } else page("b-row") }
        source.dayBody = { if (it == a) withContext(NonCancellable) { oldDay.await() } else day(2) }
        val vm = MyWorkViewModel(source, LocalMyWorkCache(storage) { source.identity }, clock = { 100_000L })
        vm.start(); runCurrent()
        source.identity = b
        assertEquals(WorkSessionChange.OWNER_CHANGED, vm.bindSession())
        assertTrue(vm.state.value.items.isEmpty()); assertNull(vm.state.value.day); assertEquals(WorkFilters(), vm.state.value.filters)
        assertEquals(1, source.missions.size) // bind does not start hidden work
        vm.start(); runCurrent()
        oldPage.complete(page("old-private-row")); oldDay.complete(day(99)); advanceUntilIdle()
        assertEquals("b-row", vm.state.value.items.single().id); assertEquals(2, vm.state.value.day!!.calls)
        assertEquals(1, storage.writes.size); assertTrue(storage.writes.single().contains(b.ownerKey))
        assertFalse(storage.values.values.any { it.contains("old-private-row") })
    }

    @Test fun sameQueryAndFilterLateReplyOrErrorCannotReplaceNewActorState() = runTest(dispatcher) {
        val a = owner(); val b = owner("actor-b", "staff-b")
        for (fails in listOf(false, true)) {
            val source = Source(a)
            val oldSearch = CompletableDeferred<List<MissionItem>>()
            source.searchBody = { if (it.identity == a) withContext(NonCancellable) {
                val result = oldSearch.await(); if (fails) error("Old actor failure") else result
            } else listOf(MissionItem(id = "b-search", kind = "followup")) }
            val vm = MyWorkViewModel(source, clock = { 100_000L })
            vm.start(); advanceUntilIdle(); vm.setFilters(WorkFilters(selectedStaffId = "picked-a", organizationType = "clinic"))
            vm.setSearch("same"); advanceTimeBy(300); runCurrent()
            source.identity = b; vm.bindSession()
            assertEquals("", vm.state.value.searchQuery); assertEquals(WorkFilters(), vm.state.value.filters)
            vm.start(); vm.setSearch("same"); advanceTimeBy(300); runCurrent()
            oldSearch.complete(listOf(MissionItem(id = "old-search", kind = "followup"))); advanceUntilIdle()
            assertEquals("b-search", vm.state.value.searchResults!!.single().id)
            assertNull(vm.state.value.error); assertFalse(vm.state.value.searching)
        }
    }

    @Test fun lateSearchForSameQueryWithDifferentScopeIsDropped() = runTest(dispatcher) {
        val source = Source(owner()); val old = CompletableDeferred<List<MissionItem>>()
        source.searchBody = { request -> if (request.filters?.organizationType == null) withContext(NonCancellable) { old.await() }
            else listOf(MissionItem(id = "new-filter", kind = "followup")) }
        val vm = MyWorkViewModel(source, clock = { 100_000L })
        vm.start(); advanceUntilIdle(); vm.setSearch("same"); advanceTimeBy(300); runCurrent()
        vm.setFilters(WorkFilters(organizationType = "clinic")); runCurrent()
        old.complete(listOf(MissionItem(id = "old-filter", kind = "followup"))); advanceUntilIdle()
        assertEquals("new-filter", vm.state.value.searchResults!!.single().id)
    }

    @Test fun logoutMissingStaffAndChangedOriginClearWithoutAnyHiddenRequest() = runTest(dispatcher) {
        val original = owner(); val source = Source(original)
        source.missionBody = { page("private-row") }; source.dayBody = { day(4) }
        val vm = MyWorkViewModel(source, clock = { 100_000L })
        vm.start(); advanceUntilIdle(); vm.setSearch("query"); advanceUntilIdle()
        val count = source.missions.size
        source.identity = WorkSessionIdentity.create("actor-a", null, "https://api.test")
        assertEquals(WorkSessionChange.OWNER_CHANGED, vm.bindSession())
        vm.start(); vm.refresh(); vm.loadMore(); vm.setSearch("same"); vm.onCallEnded()
        advanceTimeBy(30_000); runCurrent()
        assertEquals(count, source.missions.size); assertTrue(vm.state.value.items.isEmpty())
        assertNull(vm.state.value.counts); assertNull(vm.state.value.day); assertNull(vm.state.value.searchResults)
        assertEquals(WorkSessionChange.UNCHANGED, vm.bindSession())
        source.identity = owner(host = "https://other.test")
        assertEquals(WorkSessionChange.OWNER_CHANGED, vm.bindSession()); assertEquals(count, source.missions.size)
        assertEquals(WorkSessionChange.UNCHANGED, vm.bindSession())
    }

    @Test fun tokenRenewalInvalidatesPendingWorkButPreservesPaintFiltersAndActivation() = runTest(dispatcher) {
        val source = Source(owner()); val storage = Storage()
        source.missionBody = { page("painted") }; source.dayBody = { day(3) }
        val vm = MyWorkViewModel(source, LocalMyWorkCache(storage) { source.identity }, clock = { 100_000L })
        vm.start(); advanceUntilIdle(); vm.setFilters(WorkFilters(organizationType = "clinic")); advanceUntilIdle()
        vm.setSearch("same"); advanceUntilIdle()
        val filters = vm.state.value.filters; val rows = vm.state.value.items; val query = vm.state.value.searchQuery
        val old = CompletableDeferred<MissionPage>()
        source.missionBody = { withContext(NonCancellable) { old.await() } }
        vm.refresh(userInitiated = true); runCurrent()
        val writes = storage.writes.size; val requests = source.missions.size
        source.identity = owner(token = "renewed-a")
        assertEquals(WorkSessionChange.RENEWED, vm.bindSession())
        assertEquals(rows, vm.state.value.items); assertEquals(filters, vm.state.value.filters); assertEquals(query, vm.state.value.searchQuery)
        assertNotNull(vm.state.value.day); assertFalse(vm.state.value.refreshing)
        vm.start(); runCurrent(); assertEquals(requests, source.missions.size) // started remains true
        assertEquals(WorkSessionChange.UNCHANGED, vm.bindSession())
        old.complete(page("stale-renewal")); advanceUntilIdle()
        assertEquals(rows, vm.state.value.items); assertEquals(writes, storage.writes.size)
    }

    @Test fun unchangedBindingKeepsFiltersDirectoryAndDoesNotReadAgainOnModalCycles() = runTest(dispatcher) {
        val source = Source(owner())
        source.missionBody = { page("own-row") }
        source.directoryBody = { WorkStaffDirectory(staffOptions = listOf(WorkStaffOption("own-staff", "Synthetic staff"))) }
        val vm = MyWorkViewModel(source, clock = { 100_000L })
        vm.start(); advanceUntilIdle(); vm.setFilters(WorkFilters(organizationType = "clinic")); advanceUntilIdle()
        assertEquals("own-staff", vm.staffOptions().single().staffId)
        val before = source.missions.size
        repeat(4) { assertEquals(WorkSessionChange.UNCHANGED, vm.bindSession()); vm.start() }
        assertEquals("own-staff", vm.staffOptions().single().staffId)
        assertEquals(1, source.directories); assertEquals(before, source.missions.size)
        assertEquals("clinic", vm.state.value.filters.organizationType)
        source.identity = owner("actor-b", "staff-b"); vm.bindSession()
        source.directoryBody = { WorkStaffDirectory(staffOptions = listOf(WorkStaffOption("b-staff", "Synthetic B"))) }
        assertEquals("b-staff", vm.staffOptions().single().staffId); assertEquals(2, source.directories)
    }

    @Test fun oldAfterCallLookupAndDelayedRefreshNeverReadOrPaintForNewOwner() = runTest(dispatcher) {
        val a = owner(); val source = Source(a)
        val oldLookup = CompletableDeferred<List<MissionItem>>()
        source.searchBody = { withContext(NonCancellable) { oldLookup.await() } }
        val vm = MyWorkViewModel(source, clock = { 100_000L })
        vm.start(); advanceUntilIdle()
        vm.onCallEnded("synthetic-lead", "9000000000", 90_000); runCurrent()
        source.identity = owner("actor-b", "staff-b"); vm.bindSession()
        val reads = source.missions.size; val searches = source.searches.size
        oldLookup.complete(emptyList()); advanceTimeBy(20_000); runCurrent()
        assertNull(vm.state.value.notConnected); assertEquals(reads, source.missions.size); assertEquals(searches, source.searches.size)
    }

    @Test fun noSourceSendOccursIfActorChangesBetweenSnapshotAndDispatch() = runTest(dispatcher) {
        val source = Source(owner()); val b = owner("actor-b", "staff-b")
        source.beforeDispatch = { source.identity = b }
        val vm = MyWorkViewModel(source, clock = { 100_000L })
        vm.start(); advanceUntilIdle()
        assertTrue(source.missions.isEmpty()); assertTrue(source.days.isEmpty())
        assertTrue(vm.state.value.items.isEmpty()); assertNull(vm.state.value.error)
    }

    @Test fun scopedCacheNeverReadsLegacyOrWritesThroughStaleIdentityOrGeneration() {
        val a = owner(); var current: WorkSessionIdentity? = a; var valid = true
        val storage = Storage().apply { values["mywork_staff-a_legacy"] = "old-unknown-bytes" }
        val cache = LocalMyWorkCache(storage) { current }
        assertNull(cache.load("legacy")); cache.save("legacy", page("must-not-write"))
        assertTrue(storage.reads.isEmpty()); assertTrue(storage.writes.isEmpty())
        val snapshot = cache.snapshot(a) { valid }
        snapshot.save("view", page("a-row"))
        assertEquals("mywork_v2_${a.ownerKey}_view", storage.writes.single())
        assertEquals("a-row", snapshot.load("view")!!.items.single().id)
        assertFalse(storage.writes.single().contains("actor-a"))
        current = owner("actor-b", "staff-b")
        val reads = storage.reads.size; val writes = storage.writes.size
        assertNull(snapshot.load("view")); snapshot.save("view", page("stale"))
        assertEquals(reads, storage.reads.size); assertEquals(writes, storage.writes.size)
        current = owner(token = "renewed-a")
        assertNull(snapshot.load("view")); snapshot.save("view", page("stale-token"))
        assertEquals(reads, storage.reads.size); assertEquals(writes, storage.writes.size)
        current = a; valid = false
        assertNull(snapshot.load("view")); snapshot.save("view", page("stale-generation"))
        assertEquals(reads, storage.reads.size); assertEquals(writes, storage.writes.size)
        assertNull(cache.snapshot(null) { true }.load("view"))
        assertEquals("old-unknown-bytes", storage.values["mywork_staff-a_legacy"])
        valid = true; current = a
        storage.onRead = { current = owner("actor-b", "staff-b") }
        assertNull(snapshot.load("view")) // account changes during the storage read
        storage.onRead = null; current = a
        var checks = 0
        cache.snapshot(a) { ++checks == 1 }.save("view", page("changed-generation-during-serialization"))
        assertEquals(writes, storage.writes.size)
    }

    @Test fun identityNormalizesTrustedOriginAndRejectsUnknownOwnership() {
        assertEquals(owner(), owner(host = "https://API.TEST:443/ignored/path"))
        assertEquals("Bearer actor-a", owner().expectedSessionBearer)
        assertNull(WorkSessionIdentity.create(null, "staff-a", "https://api.test"))
        assertNull(WorkSessionIdentity.create("actor-a", null, "https://api.test"))
        assertNull(WorkSessionIdentity.create("actor-a", "staff-a", "http://api.test"))
        assertNull(WorkSessionIdentity.create("actor-a", "staff-a", "https://user@api.test"))
        assertTrue(owner().sameOwner(owner(token = "renewed-a")))
        assertEquals(owner().ownerKey, owner(token = "renewed-a").ownerKey)
    }
}
