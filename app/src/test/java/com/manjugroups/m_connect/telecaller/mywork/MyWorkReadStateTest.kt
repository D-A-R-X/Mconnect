package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MyWorkReadStateTest {
    @Test fun shortSearchIsInputGuidanceNotAnEmptyServerResult() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val actor = MyWorkReadActor.capture("staff", "synthetic", "https://synthetic.invalid")!!
            var reads = 0
            val source = MyWorkReadSource({ actor }) { _, _, _ -> reads++; JsonParser.parseString("[]") }
            val model = MyWorkReadViewModel(source, { actor }, { 1000 })
            model.search("a")
            model.show(MyWorkReadQuery("2026-11-30", "2026-11-30"))
            runCurrent()
            assertEquals(0, reads)
            assertEquals("Enter at least two characters to search.", model.state.value.error)
            model.hide()
        } finally { Dispatchers.resetMain() }
    }
    @Test fun deniedReadShowsPermissionErrorWithoutAutomaticRetryOrEmptySuccess() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val actor = MyWorkReadActor.capture("staff", "synthetic", "https://synthetic.invalid")!!
            var reads = 0
            val source = MyWorkReadSource({ actor }) { _, _, _ ->
                reads++; throw MyWorkReadFailure.from(200, null, "FORBIDDEN", null, 1000)
            }
            val model = MyWorkReadViewModel(source, { actor }, { 1000 })
            model.show(MyWorkReadQuery("2026-11-30", "2026-11-30"))
            runCurrent()
            assertEquals("My Work isn't available for your account. Contact your administrator.", model.state.value.error)
            assertFalse(model.state.value.loading)
            assertEquals(1, reads)
            assertNull(model.state.value.page)
            model.hide()
        } finally { Dispatchers.resetMain() }
    }
    @Test fun hiddenScreenDoesNotRefreshAndDiscardsInFlightResult() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val actor = MyWorkReadActor.capture("staff", "synthetic", "https://synthetic.invalid")!!
            var reads = 0
            val reply = CompletableDeferred<Unit>()
            val source = MyWorkReadSource({ actor }) { _, _, _ ->
                reads++; reply.await()
                JsonParser.parseString("[]")
            }
            val model = MyWorkReadViewModel(source, { actor }, { 1000 })
            model.search("Synthetic")
            runCurrent()
            assertEquals(0, reads)
            model.show(MyWorkReadQuery("2026-11-30", "2026-11-30"))
            runCurrent()
            assertEquals(1, reads)
            model.hide()
            reply.complete(Unit)
            runCurrent()
            assertTrue(model.state.value.items.isEmpty())
            assertFalse(model.state.value.loading)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun accountChangeClearsPreviouslyPaintedRowsBeforeAnotherRead() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            var actor = MyWorkReadActor.capture("staff-a", "synthetic-a", "https://synthetic.invalid")!!
            val source = MyWorkReadSource({ actor }) { _, _, _ -> JsonParser.parseString("[{\"id\":\"original-work\"}]") }
            val model = MyWorkReadViewModel(source, { actor }, { 1000 })
            model.search("Synthetic")
            model.show(MyWorkReadQuery("2026-11-30", "2026-11-30"))
            runCurrent()
            assertEquals("original-work", model.state.value.items.single().id)
            model.hide()
            actor = MyWorkReadActor.capture("staff-b", "synthetic-b", "https://synthetic.invalid")!!
            model.show(MyWorkReadQuery("2026-11-30", "2026-11-30"))
            assertTrue(model.state.value.items.isEmpty())
            model.hide()
            runCurrent()
        } finally { Dispatchers.resetMain() }
    }

    @Test fun identicalRefreshWhileLoadingDoesNotFanOutRequests() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val actor = MyWorkReadActor.capture("staff", "synthetic", "https://synthetic.invalid")!!
            var reads = 0
            val pending = CompletableDeferred<Unit>()
            val source = MyWorkReadSource({ actor }) { _, _, _ ->
                reads++; pending.await(); JsonParser.parseString("[]")
            }
            val model = MyWorkReadViewModel(source, { actor }, { 1000 })
            model.search("Synthetic")
            model.show(MyWorkReadQuery("2026-11-30", "2026-11-30"))
            runCurrent()
            model.refresh(); model.refresh()
            runCurrent()
            assertEquals(1, reads)
            model.hide()
            runCurrent()
        } finally { Dispatchers.resetMain() }
    }

    @Test fun missionPagingKeepsFiltersAndNeverClaimsOrPrefetchesPhone() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val actor = MyWorkReadActor.capture("staff", "synthetic", "https://synthetic.invalid")!!
            val reads = mutableListOf<Map<String, Any?>>()
            val source = MyWorkReadSource({ actor }) { _, name, args ->
                assertEquals("getMyMission", name)
                reads += args
                val page = args["page"] as Int
                JsonParser.parseString("""{"items":[{"id":"work-$page"}],"page":$page,"pageSize":30,"totalItems":31,"totalPages":2,"countsAvailable":true,"stageCounts":{"yet_to_call":0,"ai_processing":0,"outcome_pending":0,"completed":31},"sourceComplete":true,"itemsCapped":false,"projectionPending":false,"rollupRefreshing":false}""")
            }
            val model = MyWorkReadViewModel(source, { actor }, { 1000 })
            model.show(MyWorkReadQuery("2026-11-30", "2026-11-30", "completed", "followup"))
            runCurrent()
            assertEquals(1, reads.size)
            assertEquals(31, model.state.value.page?.stageCounts?.get("completed"))
            model.nextPage()
            runCurrent()
            assertEquals(2, reads.size)
            assertEquals(listOf("work-1", "work-2"), model.state.value.items.map { it.id })
            assertEquals(reads[0].filterKeys { it != "page" }, reads[1].filterKeys { it != "page" })
            model.nextPage()
            runCurrent()
            assertEquals(2, reads.size)
            model.hide()
        } finally { Dispatchers.resetMain() }
    }
}
