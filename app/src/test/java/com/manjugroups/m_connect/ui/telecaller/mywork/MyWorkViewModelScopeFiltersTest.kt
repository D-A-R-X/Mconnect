package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.telecaller.mywork.LeadTimelineData
import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.MissionPage
import com.manjugroups.m_connect.telecaller.mywork.MyWorkCache
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import com.manjugroups.m_connect.telecaller.mywork.MyWorkSource
import com.manjugroups.m_connect.telecaller.mywork.WorkFilters
import com.manjugroups.m_connect.telecaller.mywork.WorkStaffDirectory
import com.manjugroups.m_connect.telecaller.mywork.WorkStaffOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** AX-276: telecaller / org-type filters in the My Work ViewModel. */
@OptIn(ExperimentalCoroutinesApi::class)
class MyWorkViewModelScopeFiltersTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private class FakeSource(
        var pages: (WorkFilters, Int) -> MissionPage = { _, _ -> MissionPage(totalPages = 1) },
    ) : MyWorkSource {
        val calls = mutableListOf<WorkFilters>()
        val searchFilters = mutableListOf<WorkFilters?>()
        var directory: () -> WorkStaffDirectory? = { null }
        var directoryCalls = 0
        override suspend fun mission(filters: WorkFilters, page: Int, nowMs: Long): MissionPage {
            calls += filters
            return pages(filters, page)
        }
        override suspend fun search(query: String, nowMs: Long): List<MissionItem> {
            searchFilters += null
            return emptyList()
        }
        override suspend fun search(query: String, nowMs: Long, filters: WorkFilters): List<MissionItem> {
            searchFilters += filters
            return emptyList()
        }
        override suspend fun timeline(leadId: String): LeadTimelineData? = null
        override suspend fun staffDirectory(): WorkStaffDirectory? {
            directoryCalls++
            return directory()
        }
    }

    private class MemoryCache : MyWorkCache {
        val map = mutableMapOf<String, MissionPage>()
        override fun load(viewKey: String) = map[viewKey]
        override fun save(viewKey: String, page: MissionPage) { map[viewKey] = page }
    }

    @Test fun defaultViewSendsNoScopeFilters() = runTest(dispatcher) {
        val source = FakeSource()
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); advanceUntilIdle()
        assertEquals(WorkFilters(), source.calls.single())
        assertEquals(0, source.directoryCalls) // the directory is only read when the sheet asks
    }

    @Test fun defaultCacheKeyIsUnchanged() {
        val f = WorkFilters()
        val old = listOf(
            f.stage.wire, f.queue.wire, f.datePreset.name, f.customStart, f.customEnd, f.sort.wire, f.leadStatus, f.outcome,
        ).joinToString("_") { it ?: "" }
        assertEquals(old, MyWorkViewModel.viewKey(f))
        assertTrue(MyWorkViewModel.viewKey(f.copy(selectedStaffId = "s1")) != old)
        assertTrue(MyWorkViewModel.viewKey(f.copy(organizationType = "clinic")) != old)
    }

    @Test fun selectionAdjustedResetsPickerAndNotifies() = runTest(dispatcher) {
        val cache = MemoryCache()
        val source = FakeSource { f, _ ->
            MissionPage(totalPages = 1, canViewTeam = true, selectionAdjusted = f.selectedStaffId != null)
        }
        val vm = MyWorkViewModel(source, cache, clock = { 0L })
        val notices = mutableListOf<String>()
        val collector = launch { vm.notices.collect { notices += it } }
        vm.start(); advanceUntilIdle()
        val picked = WorkFilters(selectedStaffId = "gone", selectedStaffName = "Left team", organizationType = "clinic")
        vm.setFilters(picked); advanceUntilIdle()

        assertNull(vm.state.value.filters.selectedStaffId)
        assertNull(vm.state.value.filters.selectedStaffName)
        assertEquals("clinic", vm.state.value.filters.organizationType)
        assertEquals(listOf(MyWorkViewModel.SELECTION_ADJUSTED_NOTICE), notices)
        // The last read is the reset view; the adjusted reply was not cached under the pick.
        assertNull(source.calls.last().selectedStaffId)
        assertNull(cache.map[MyWorkViewModel.viewKey(picked)])
        collector.cancel()
    }

    @Test fun searchCarriesScopeFilters() = runTest(dispatcher) {
        val source = FakeSource()
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); advanceUntilIdle()
        vm.setFilters(WorkFilters(selectedStaffId = "s1", organizationType = "lab")); advanceUntilIdle()
        vm.setSearch("priya"); advanceUntilIdle()
        assertEquals("s1", source.searchFilters.last()!!.selectedStaffId)
        assertEquals("lab", source.searchFilters.last()!!.organizationType)
        // Changing the telecaller re-runs the open search.
        val before = source.searchFilters.size
        vm.clearFilter(MyWorkFormat.FilterKey.STAFF); advanceUntilIdle()
        assertEquals(before + 1, source.searchFilters.size)
        assertNull(source.searchFilters.last()!!.selectedStaffId)
    }

    @Test fun staffOptionsUseDirectoryOnceThenFallBack() = runTest(dispatcher) {
        val source = FakeSource { _, _ ->
            MissionPage(totalPages = 1, canViewTeam = true, staffOptions = listOf(WorkStaffOption("f1", "Fallback")))
        }
        val vm = MyWorkViewModel(source, clock = { 0L })
        vm.start(); advanceUntilIdle()

        source.directory = { throw IllegalStateException("offline") }
        assertEquals(listOf("f1"), vm.staffOptions().map { it.staffId })

        source.directory = { WorkStaffDirectory("team", true, listOf(WorkStaffOption("d1", "Dir"))) }
        assertEquals(listOf("d1"), vm.staffOptions().map { it.staffId })
        assertEquals(listOf("d1"), vm.staffOptions().map { it.staffId })
        assertEquals(2, source.directoryCalls) // the live answer is kept for the session
    }
}
