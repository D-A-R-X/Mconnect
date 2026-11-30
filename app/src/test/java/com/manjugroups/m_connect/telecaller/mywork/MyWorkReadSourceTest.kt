package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MyWorkReadSourceTest {
    @Test fun declaredBackoffBlocksNetworkOnlyUntilDeadline() = runTest {
        var time = 1000L
        var current = actor()
        var count = 0
        val source = MyWorkReadSource({ current }, { time }) { _, _, _ ->
            count++
            if (count == 1) throw MyWorkReadFailure.from(429, null, null, "10", time)
            JsonParser.parseString("[]")
        }
        try { source.search(current, "test", time); fail("Expected rate limit") } catch (_: MyWorkReadFailure) { }
        try { source.search(current, "test", time); fail("Expected local backoff") } catch (_: MyWorkReadFailure) { }
        assertEquals(1, count)
        time = 11000
        assertTrue(source.search(current, "test", time).isEmpty())
        assertEquals(2, count)
        current = actor("new-session")
        assertTrue(source.search(current, "test", time).isEmpty())
        assertEquals(3, count)
    }
    @Test fun backoffForAnotherActorDoesNotSuppressCurrentAuthorizedRead() = runTest {
        var current = actor()
        var count = 0
        val source = MyWorkReadSource({ current }, { 1000L }) { _, _, _ ->
            count++
            if (count == 1) throw MyWorkReadFailure.from(429, null, null, "10", 1000)
            JsonParser.parseString("[]")
        }
        try { source.search(current, "test", 1000); fail("Expected rate limit") } catch (_: MyWorkReadFailure) { }
        current = actor("another-session")
        assertTrue(source.search(current, "test", 1000).isEmpty())
        assertEquals(2, count)
    }
    private fun actor(token: String = "synthetic-a", host: String = "https://synthetic.invalid/") =
        MyWorkReadActor.capture("staff-a", "Bearer $token", host)!!

    @Test fun actorDiagnosticsNeverExposeBearer() {
        assertFalse(actor().toString().contains("synthetic-a"))
        assertNull(MyWorkReadActor.capture("staff-a", "Bearer ", "https://synthetic.invalid"))
        assertNull(MyWorkReadActor.capture("staff-a", "Bearer synthetic", "http://synthetic.invalid"))
    }

    @Test fun staleActorCannotDispatchAnyRead() = runTest {
        var requests = 0
        val source = MyWorkReadSource({ actor("new-session") }) { _, _, _ ->
            requests++; JsonParser.parseString("[]")
        }
        try { source.search(actor(), "test", 1000); fail("Expected cancellation") }
        catch (_: CancellationException) { }
        assertEquals(0, requests)
    }

    @Test fun lateResponseCannotEscapeToAnotherAccount() = runTest {
        val original = actor()
        var current = original
        val source = MyWorkReadSource({ current }) { _, _, _ ->
            current = actor("replacement")
            JsonParser.parseString("[{\"id\":\"synthetic-work\"}]")
        }
        try { source.search(original, "test", 1000); fail("Expected cancellation") }
        catch (_: CancellationException) { }
    }

    @Test fun backendSwitchRejectsOriginalReceipt() {
        assertFalse(actor().matches(actor(host = "https://other.invalid/")))
    }

    @Test fun searchIsOneReadWithOriginalBearerAndRegisteredFields() = runTest {
        val original = actor()
        var count = 0
        val source = MyWorkReadSource({ original }) { bearer, name, args ->
            count++
            assertEquals("Bearer synthetic-a", bearer)
            assertEquals("searchMyMission", name)
            assertEquals(mapOf("query" to "Synthetic", "now" to 1000L, "limit" to 30), args)
            JsonParser.parseString("[]")
        }
        assertTrue(source.search(original, " Synthetic ", 1000).isEmpty())
        assertEquals(1, count)
    }
}
