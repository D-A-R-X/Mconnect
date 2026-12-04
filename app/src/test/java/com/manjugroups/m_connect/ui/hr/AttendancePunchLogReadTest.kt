package com.manjugroups.m_connect.ui.hr

import com.manjugroups.m_connect.network.ApiService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class AttendancePunchLogReadTest {
    @Test fun invalidOrMissingRowIdentityNeverDefaultsToMyAttendance() {
        for (staff in listOf(null, "", " ", "staff&other=1")) {
            assertNull(AttendancePunchLogRead.target(staff, "2026-12-02"))
        }
        for (date in listOf(null, "", "2026-02-30", "2026-12-02extra", "2026-12-02\n", "٢٠٢٦-١٢-٠٢", "0000-01-01")) {
            assertNull(AttendancePunchLogRead.target("staff-b", date))
        }
    }

    @Test fun allRowLoadsItsOwnStaffAndDateUsingReadOnlyAuthenticatedApi() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody("""{"success":true,"sessions":[{"punchInTime":"2026-12-01T04:00:00Z","source":"biometric","punchOutSource":"mobile","totalMinutes":40}],"cumulativeMinutes":40,"sessionCount":1} """))
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create()).build().create(ApiService::class.java)
            val result = AttendancePunchLogRead.load(api, "Bearer synthetic", AttendancePunchLogRead.target("staff-b", "2026-12-01")!!) { true }
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/api/hr/attendance/day-sessions?date=2026-12-01&staffId=staff-b", request.path)
            assertEquals("Bearer synthetic", request.getHeader("Authorization"))
            assertEquals("biometric", result.sessions!!.single().source)
            assertEquals("mobile", result.sessions!!.single().punchOutSource)
            assertEquals(40, result.cumulativeMinutes)
        } finally { server.shutdown() }
    }

    @Test fun emptyDayIsSuccessButBusinessRefusalIsNotAnEmptyDay() = runBlocking {
        val target = AttendancePunchLogRead.target("staff-b", "2026-12-02")!!
        val empty = AttendancePunchLogRead.read(target, { true }) { com.manjugroups.m_connect.network.DaySessionsResponse(true) }
        assertTrue(empty.sessions.orEmpty().isEmpty())
        try {
            AttendancePunchLogRead.read(target, { true }) { com.manjugroups.m_connect.network.DaySessionsResponse(false) }
            fail("Business refusal must reach the error UI")
        } catch (_: java.io.IOException) { }
    }

    @Test fun accountOrRowChangeDuringReadCannotPublishTheOldResponse() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var current = true
        var published = false
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            try {
                AttendancePunchLogRead.read(AttendancePunchLogRead.target("staff-b", "2026-12-02")!!, { current }) {
                    gate.await()
                    com.manjugroups.m_connect.network.DaySessionsResponse(true)
                }
                published = true
            } catch (_: CancellationException) { }
        }
        current = false
        gate.complete(Unit)
        read.await()
        assertFalse(published)
        var calls = 0
        try {
            AttendancePunchLogRead.read(AttendancePunchLogRead.target("staff-b", "2026-12-02")!!, { false }) {
                calls++
                com.manjugroups.m_connect.network.DaySessionsResponse(true)
            }
            fail("Stale request must not start")
        } catch (_: CancellationException) { }
        assertEquals(0, calls)
    }

    @Test fun restoredViewerStampChangesWithStaffTokenOrBackendAndContainsNoBearer() {
        val stamp = AttendancePunchLogRead.viewerStamp("a", "secret-test-token", "https://example.test")!!
        assertEquals(64, stamp.length)
        assertFalse(stamp.contains("secret"))
        assertNotEquals(stamp, AttendancePunchLogRead.viewerStamp("b", "secret-test-token", "https://example.test"))
        assertNotEquals(stamp, AttendancePunchLogRead.viewerStamp("a", "renewed-token", "https://example.test"))
        assertNotEquals(stamp, AttendancePunchLogRead.viewerStamp("a", "secret-test-token", "https://other.test"))
        assertNull(AttendancePunchLogRead.viewerStamp(null, "token", "https://example.test"))
    }

    @Test fun deniedAndUnavailableLogsStayErrorsAndNeverTriggerWritesOrFallbackToSelf() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create()).build().create(ApiService::class.java)
            for (status in listOf(401, 403, 500)) {
                server.enqueue(MockResponse().setResponseCode(status).setBody("""{"success":false,"error":"Synthetic refusal"}"""))
                try {
                    AttendancePunchLogRead.load(api, "Bearer synthetic", AttendancePunchLogRead.target("staff-b", "2026-12-01")!!) { true }
                    fail("A refused read is not an empty day")
                } catch (error: retrofit2.HttpException) { assertEquals(status, error.code()) }
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("staff-b", request.requestUrl!!.queryParameter("staffId"))
            }
            assertEquals(3, server.requestCount)
        } finally { server.shutdown() }
    }
}
