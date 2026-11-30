package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.telecaller.core.TelecallerCoreException
import com.manjugroups.m_connect.telecaller.mywork.LeadTimelineData
import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.MissionPage
import com.manjugroups.m_connect.telecaller.mywork.MyWorkCache
import com.manjugroups.m_connect.telecaller.mywork.MyWorkSource
import com.manjugroups.m_connect.telecaller.mywork.WorkFilters
import com.manjugroups.m_connect.telecaller.mywork.WorkQueue
import com.manjugroups.m_connect.telecaller.mywork.WorkStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import okhttp3.ResponseBody.Companion.toResponseBody

@OptIn(ExperimentalCoroutinesApi::class)
class MyWorkViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun items(prefix: String, n: Int) = (1..n).map { MissionItem(id = "work:$prefix$it", kind = "followup") }

    private class FakeSource(
        var pages: (WorkFilters, Int) -> MissionPage,
    ) : MyWorkSource {
        val calls = mutableListOf<Pair<WorkFilters, Int>>()
        var searchResult: List<MissionItem> = emptyList()
        var searches = 0
        var fail: Exception? = null
        override suspend fun mission(filters: WorkFilters, page: Int, nowMs: Long): MissionPage {
            calls += filters to page
            fail?.let { throw it }
            return pages(filters, page)
        }
        override suspend fun search(query: String, nowMs: Long): List<MissionItem> { searches++; return searchResult }
        override suspend fun timeline(leadId: String): LeadTimelineData? = null
    }

    private class MemoryCache : MyWorkCache {
        val map = mutableMapOf<String, MissionPage>()
        override fun load(viewKey: String) = map[viewKey]
        override fun save(viewKey: String, page: MissionPage) { map[viewKey] = page }
    }

    @Test fun onlyDeliberateRefreshResetsUnsupportedCatalogueReceipt() = runTest(dispatcher) {
        val delegate = FakeSource { _, _ -> MissionPage(totalPages = 1) }
        var reads = 0
        val source = object : MyWorkSource by delegate {
            // Preserve this fake's exact-404 override when production captures a scoped source.
            override fun forSession(identity: com.manjugroups.m_connect.telecaller.mywork.WorkSessionIdentity?): MyWorkSource = this
            override fun optionalReadIdentity() = com.manjugroups.m_connect.telecaller.mywork.WorkReadIdentity("actor", "https://api.test")
            override suspend fun organizationTypes(): List<com.manjugroups.m_connect.telecaller.mywork.WorkOrgOption> {
                reads++
                throw retrofit2.HttpException(retrofit2.Response.error<Unit>(404, "{}".toResponseBody()))
            }
        }
        val vm = MyWorkViewModel(source, clock = { 0L })
        suspend fun openCatalogue() {
            try { vm.organizationTypes(); org.junit.Assert.fail("Expected legacy presentation") }
            catch (_: com.manjugroups.m_connect.telecaller.mywork.CatalogueUnsupported) { }
        }
        openCatalogue(); openCatalogue(); assertEquals(1, reads)
        vm.refresh(); vm.onCallEnded(); advanceUntilIdle()
        openCatalogue(); assertEquals(1, reads)
        vm.refresh(userInitiated = true); runCurrent()
        openCatalogue(); assertEquals(2, reads)
    }

    @Test fun pullRefreshDropsAnOlderNonCancellableReply() = runTest(dispatcher) {
        val old = kotlinx.coroutines.CompletableDeferred<MissionPage>()
        var calls = 0
        val source = object : MyWorkSource {
            override suspend fun mission(filters: WorkFilters, page: Int, nowMs: Long): MissionPage {
                calls++
                return if (calls == 1) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { old.await() }
                else MissionPage(items = items("new", 1), totalPages = 1)
            }
            override suspend fun search(query: String, nowMs: Long) = emptyList<MissionItem>()
            override suspend fun timeline(leadId: String): LeadTimelineData? = null
        }
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); runCurrent()
        vm.refresh(userInitiated = true); runCurrent()
        old.complete(MissionPage(items = items("old", 1), totalPages = 1))
        advanceUntilIdle()
        assertEquals("work:new1", vm.state.value.items.single().id)
    }

    @Test fun hidingScreenCancelsRemainingAfterCallReads() = runTest(dispatcher) {
        val source = FakeSource { _, _ -> MissionPage(totalPages = 1) }
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); advanceUntilIdle()
        vm.onCallEnded(); runCurrent()
        val visibleReads = source.calls.size
        vm.cancelAfterCallRefresh()
        advanceTimeBy(20_000); runCurrent()
        assertEquals(visibleReads, source.calls.size)
    }

    @Test fun loadsAndPagesAppend() = runTest(dispatcher) {
        val source = FakeSource { _, page -> MissionPage(items = items("p$page-", 30), totalPages = 2, page = page) }
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start()
        assertTrue(vm.state.value.loading)
        advanceUntilIdle()
        assertEquals(30, vm.state.value.items.size)
        assertTrue(vm.state.value.hasMore)
        vm.loadMore()
        advanceUntilIdle()
        assertEquals(60, vm.state.value.items.size)
        assertFalse(vm.state.value.hasMore)
    }

    @Test fun refreshReloadsEveryLoadedPage() = runTest(dispatcher) {
        val source = FakeSource { _, page -> MissionPage(items = items("p$page-", 30), totalPages = 3, page = page) }
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); advanceUntilIdle()
        vm.loadMore(); advanceUntilIdle()
        source.calls.clear()
        vm.refresh(); advanceUntilIdle()
        assertEquals(listOf(1, 2), source.calls.map { it.second })
        assertEquals(60, vm.state.value.items.size)
    }

    @Test fun cacheGivesAnInstantFirstPaint() = runTest(dispatcher) {
        val cache = MemoryCache()
        val source = FakeSource { _, _ -> MissionPage(items = items("live", 2), totalPages = 1) }
        cache.map[MyWorkViewModel.viewKey(WorkFilters())] = MissionPage(items = items("cached", 1), totalPages = 1)
        val vm = MyWorkViewModel(source, cache, clock = { 0L })
        vm.start()
        assertFalse(vm.state.value.loading)
        assertTrue(vm.state.value.fromCache)
        assertEquals("work:cached1", vm.state.value.items.single().id)
        advanceUntilIdle()
        assertFalse(vm.state.value.fromCache)
        assertEquals(2, vm.state.value.items.size)
        assertEquals(2, cache.map[MyWorkViewModel.viewKey(WorkFilters())]!!.items.size)
    }

    @Test fun changingStageDropsOldReplies() = runTest(dispatcher) {
        val source = FakeSource { f, _ -> MissionPage(items = items(f.stage.wire, 1), totalPages = 1) }
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start()
        vm.setStage(WorkStage.COMPLETED)
        advanceUntilIdle()
        assertEquals("work:completed1", vm.state.value.items.single().id)
    }

    @Test fun queueChangeJumpsToFirstStageWithWork() = runTest(dispatcher) {
        val counts = mapOf("followup" to mapOf("yet_to_call" to 0, "outcome_pending" to 3))
        val source = FakeSource { _, _ -> MissionPage(totalPages = 1, queueStageCounts = counts) }
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); advanceUntilIdle()
        vm.setQueue(WorkQueue.FOLLOWUP); advanceUntilIdle()
        assertEquals(WorkStage.OUTCOME, vm.state.value.filters.stage)
        assertEquals("followup", source.calls.last().first.queue.wire)
    }

    @Test fun forbiddenShowsNoAccess() = runTest(dispatcher) {
        val source = FakeSource { _, _ -> MissionPage() }
        source.fail = TelecallerCoreException.Core("FORBIDDEN: missing telecaller mission permission")
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); advanceUntilIdle()
        assertTrue(vm.state.value.noAccess)
        assertEquals("You don't have access to My Work.", vm.state.value.error)
    }

    @Test fun searchIsDebouncedAndClears() = runTest(dispatcher) {
        val source = FakeSource { _, _ -> MissionPage(items = items("x", 1), totalPages = 1) }
        source.searchResult = items("found", 2)
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); advanceUntilIdle()
        vm.setSearch("t"); vm.setSearch("te"); vm.setSearch("tes")
        advanceTimeBy(100)
        assertEquals(0, source.searches)
        advanceUntilIdle()
        assertEquals(1, source.searches)
        assertEquals(2, vm.state.value.visibleItems.size)
        vm.setSearch("")
        assertNull(vm.state.value.searchResults)
        assertEquals(1, vm.state.value.visibleItems.size)
    }

    @Test fun callEndRefreshesThreeTimes() = runTest(dispatcher) {
        val source = FakeSource { _, _ -> MissionPage(items = items("x", 1), totalPages = 1) }
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); advanceUntilIdle()
        source.calls.clear()
        vm.onCallEnded()
        advanceUntilIdle()
        assertEquals(3, source.calls.size)
    }
}
