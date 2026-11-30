package com.manjugroups.m_connect.telecaller.mywork

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class OptionalWorkReadsTest {
    private fun http(code: Int) = HttpException(Response.error<Unit>(code, "{}".toResponseBody()))
    private val options = listOf(WorkOrgOption("all", "All organization types"), WorkOrgOption("custom_rehab", "Rehabilitation"))

    @Test fun unsupportedReadIsScreenActorHostLocalAndDeliberateResetRecovers() = runTest {
        var identity: WorkReadIdentity? = WorkReadIdentity("actor", "https://api.test")
        val gate = OrganizationCatalogueSession { identity }
        var requests = 0
        suspend fun unsupported() {
            try { gate.load { requests++; throw http(404) }; fail("Expected legacy marker") }
            catch (_: CatalogueUnsupported) { }
        }
        unsupported(); unsupported()
        assertEquals(1, requests)
        val choices = WorkOrgCatalog.items(WORK_ORG_TYPES.map { WorkOrgOption(it.first, it.second) }, "custom_old", "Prior label")
        assertEquals("custom_old", choices.last().value)
        assertEquals("Prior label", choices.last().label)
        gate.reset()
        assertEquals(options, gate.load { requests++; options })
        assertEquals(2, requests)
        unsupported() // remote success does not establish unsupported
        assertEquals(3, requests)
        identity = WorkReadIdentity("other", "https://api.test"); unsupported()
        identity = WorkReadIdentity("other", "https://other.test"); unsupported()
        assertEquals(5, requests)
        identity = null
        try { gate.load { requests++; options }; fail("Missing actor") } catch (_: CancellationException) { }
        assertEquals(5, requests)
    }

    @Test fun errorsAndLateActorOrCancellationNeverSeedUnsupported() = runTest {
        for (code in listOf(401, 403, 429, 503)) {
            val gate = OrganizationCatalogueSession { WorkReadIdentity("actor", "https://api.test") }
            var requests = 0
            try { gate.load { requests++; throw http(code) }; fail("HTTP error") } catch (e: HttpException) { assertEquals(code, e.code()) }
            assertEquals(options, gate.load { requests++; options })
            assertEquals(2, requests)
        }
        var identity = WorkReadIdentity("a", "https://api.test")
        val gate = OrganizationCatalogueSession { identity }
        try { gate.load { identity = WorkReadIdentity("b", "https://api.test"); throw http(404) }; fail("Old actor") }
        catch (_: CancellationException) { }
        assertEquals(options, gate.load { options })
        try { gate.load { throw java.io.IOException("offline") }; fail("Offline") } catch (_: java.io.IOException) { }
        val released = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val job = launch {
            gate.load { started.complete(Unit); withContext(NonCancellable) { released.await() }; throw http(404) }
        }
        started.await(); job.cancel(); released.complete(Unit); job.join()
        assertEquals(options, gate.load { options })
        for (response in listOf(WorkFilterOptionsResponse(false), WorkFilterOptionsResponse(true), WorkFilterOptionsResponse(true, WorkFilterOptions(null)))) {
            try { gate.load { WorkOrgCatalog.responseItems(response) }; fail("Malformed") } catch (_: java.io.IOException) { }
            assertEquals(options, gate.load { options })
        }
    }

    @Test fun issueExceptionMatchesOnlyExactOptionalGetOriginPathAnd404() {
        val base = "https://api.test"
        val url = base + OptionalWorkHttpPolicy.CATALOGUE
        var reports = 0
        fun observe(method: String, target: String, code: Int) { if (code != 401 && !OptionalWorkHttpPolicy.expectedCatalogue404(method, target, base, code)) reports++ }
        observe("GET", url, 404); assertEquals(0, reports)
        for (code in listOf(401, 403, 429, 503)) observe("GET", url, code)
        for (target in listOf("https://other.test" + OptionalWorkHttpPolicy.CATALOGUE, url.replace("https", "http"), url.replace("api.test", "api.test:444"), url + "/extra", url.replace("my-work", "%6dy-work"))) observe("GET", target, 404)
        observe("POST", url, 404)
        assertEquals(9, reports)
        assertTrue(OptionalWorkHttpPolicy.expectedCatalogue404("GET", "HTTPS://API.TEST:443" + OptionalWorkHttpPolicy.CATALOGUE, base, 404))
        for (authority in listOf("https://", "https:/api.test", "not a URL", "https://user@api.test", "https://@api.test", "https://api.test:70000")) {
            assertFalse(OptionalWorkHttpPolicy.expectedCatalogue404("GET", url, authority, 404))
            assertNull(OptionalWorkHttpPolicy.origin(authority))
        }
        for (target in listOf("https:///" + OptionalWorkHttpPolicy.CATALOGUE, "https://user@api.test" + OptionalWorkHttpPolicy.CATALOGUE)) assertFalse(OptionalWorkHttpPolicy.expectedCatalogue404("GET", target, base, 404))
    }

    @Test fun concurrentUnsupportedReadsCoalesceAndLateResetCannotRestoreReceipt() = runTest {
        val gate = OrganizationCatalogueSession { WorkReadIdentity("actor", "https://api.test") }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var requests = 0
        val first = launch {
            try { gate.load { requests++; entered.complete(Unit); release.await(); throw http(404) } }
            catch (_: CatalogueUnsupported) { }
        }
        entered.await()
        val second = launch { try { gate.load { requests++; throw http(404) } } catch (_: CatalogueUnsupported) { } }
        release.complete(Unit); first.join(); second.join()
        assertEquals(1, requests)
        gate.reset()
        try { gate.load { gate.reset(); throw http(404) }; fail("Reset invalidates in-flight receipt") } catch (_: CancellationException) { }
        assertEquals(options, gate.load { options })
    }

    // MMS: Airix App users queue tests (AppUsersReadState / AppUserWork*) are not ported.
}
