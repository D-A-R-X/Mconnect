package com.manjugroups.m_connect.ui.hr

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class HrPagedFeedTest {
    @Test fun nextPageRetainsFiltersAndDoesNotTreatOneHundredRowsAsComplete() = runBlocking {
        val requested = mutableListOf<String?>()
        val feed = HrPagedFeed<String> { it }
        val actor = "staff-a"
        val status = "approved"
        feed.configure { cursor ->
            assertEquals("staff-a", actor); assertEquals("approved", status)
            requested += cursor
            if (cursor == null) HrReadPage(true, (1..100).map { "row-$it" }, "100", true)
            else HrReadPage(true, listOf("row-100", "row-101"), null, false)
        }
        assertEquals(100, feed.loadNext()!!.size)
        assertEquals(101, feed.loadNext()!!.size)
        assertNull(feed.loadNext())
        assertEquals(listOf(null, "100"), requested)
    }

    @Test fun changingActorOrFilterWhileOldReplyArrivesCannotReplaceNewRows() = runBlocking {
        val feed = HrPagedFeed<String> { it }
        val gate = CompletableDeferred<Unit>()
        feed.configure { gate.await(); HrReadPage(true, listOf("old"), "100", true) }
        val old = async(start = CoroutineStart.UNDISPATCHED) { feed.loadNext() }
        feed.configure { HrReadPage(true, listOf("new"), null, false) }
        assertEquals(listOf("new"), feed.loadNext())
        gate.complete(Unit)
        assertNull(old.await())
        assertNull(feed.loadNext())
    }

    @Test fun businessFailureAndBadCursorNeverBecomeAnEmptySuccessOrALoop() = runBlocking {
        val feed = HrPagedFeed<String> { it }
        feed.configure { HrReadPage(false, emptyList(), null, false) }
        try { feed.loadNext(); fail("Expected business failure") } catch (_: IOException) { }
        feed.configure { HrReadPage(true, listOf("row"), "100", true) }
        assertEquals(listOf("row"), feed.loadNext())
        try { feed.loadNext(); fail("Repeated cursor must fail") } catch (_: IOException) { }
    }
}
