package com.manjugroups.m_connect.network

import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class HrMobileContractTest {
    @Test fun failedOrMissingCreditEnvelopeIsNotAConfirmedEmptyPool() {
        for (json in listOf("""{"success":false,"credits":[]}""", """{"success":true}""")) {
            try {
                Gson().fromJson(json, CompOffCreditsResponse::class.java).confirmedCredits()
                fail("Unknown/failed credits must remain retryable")
            } catch (_: java.io.IOException) { }
        }
        assertTrue(Gson().fromJson("""{"success":true,"credits":[]}""", CompOffCreditsResponse::class.java).confirmedCredits().isEmpty())
    }
    @Test fun unpaidFullDayUsesProductionDateMappingAndDecodes201() = runBlocking {
        assertLeave201(null)
    }

    @Test fun unpaidMorningHalfDayUsesSingleDateAndDecodes201() = runBlocking {
        assertLeave201("morning")
    }

    @Test fun unpaidAfternoonHalfDayUsesSingleDateAndDecodes201() = runBlocking {
        assertLeave201("afternoon")
    }

    private suspend fun assertLeave201(halfSession: String?) {
        val dates = com.manjugroups.m_connect.ui.hr.LeaveApplicationDates(java.util.TimeZone.getTimeZone("Asia/Tokyo"), java.util.Locale.US)
        val from = dates.parseWireDay("2026-11-28")!!
        val to = dates.parseWireDay("2026-11-30")!!
        val range = dates.wireRange(from, to, halfSession != null)
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"success":true,"leaveId":"synthetic-leave"}"""))
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create()).build().create(ApiService::class.java)
            val reason = if (halfSession == null) "Synthetic reason" else
                "[${if (halfSession == "morning") "Morning" else "Afternoon"}] Synthetic reason"
            val response = api.applyLeave("Bearer local-test", ApplyLeaveRequest("unpaid", range.fromDate,
                range.toDate, reason, isHalfDay = if (halfSession != null) true else null,
                halfDaySession = halfSession, halfDayType = halfSession))
            val request = server.takeRequest()
            assertEquals("POST", request.method); assertEquals("/api/hr/leaves/apply", request.path)
            assertEquals("Bearer local-test", request.getHeader("Authorization"))
            val payload = JsonParser.parseString(request.body.readUtf8()).asJsonObject
            assertEquals("unpaid", payload["leaveType"].asString)
            assertEquals("2026-11-28", payload["fromDate"].asString)
            assertEquals(if (halfSession != null) "2026-11-28" else "2026-11-30", payload["toDate"].asString)
            assertEquals(reason, payload["reason"].asString)
            val keys = mutableSetOf("leaveType", "fromDate", "toDate", "reason")
            if (halfSession != null) {
                keys += setOf("isHalfDay", "halfDaySession", "halfDayType")
                assertTrue(payload["isHalfDay"].asBoolean)
                assertEquals(halfSession, payload["halfDaySession"].asString)
                assertEquals(halfSession, payload["halfDayType"].asString)
            }
            assertEquals(keys, payload.keySet())
            assertTrue(response.success); assertEquals("synthetic-leave", response.leaveId)
            assertEquals(1, server.requestCount)
        } finally { server.shutdown() }
    }

    @Test fun leaveRefusalEnvelopeAndBusinessHttpErrorsNeverDecodeAsSuccessOrRetry() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create()).build().create(ApiService::class.java)
            val body = ApplyLeaveRequest("unpaid", "2026-11-28", "2026-11-28", "Synthetic reason")
            server.enqueue(MockResponse().setBody("""{"success":false,"leaveId":null,"error":"Synthetic refusal"}"""))
            val refused = api.applyLeave("Bearer local-test", body)
            assertFalse(refused.success); assertEquals("Synthetic refusal", refused.error)
            for (status in listOf(400, 403, 500)) {
                server.enqueue(MockResponse().setResponseCode(status).setBody(
                    """{"success":false,"error":"Uncaught Error: Synthetic business refusal\n at handler"}"""))
                try { api.applyLeave("Bearer local-test", body); fail("Expected HTTP refusal") }
                catch (error: retrofit2.HttpException) {
                    assertEquals(status, error.code())
                    assertEquals("Synthetic business refusal", com.manjugroups.m_connect.ui.hr.HrApplicationError.message(error, "Leave"))
                }
            }
            assertEquals(4, server.requestCount)
        } finally { server.shutdown() }
    }
    @Test fun halfDayLeaveBalanceDoesNotFailDeserialization() {
        val response = Gson().fromJson("""{"success":true,"balance":{"casual":12,"casualUsed":0.5,"sick":6,"sickUsed":1.5,"earned":6,"earnedUsed":0}}""", LeaveBalanceResponse::class.java)
        assertTrue(response.success)
        assertEquals(0.5, response.balance!!.casualUsed, 0.001)
        assertEquals(1.5, response.balance!!.sickUsed, 0.001)
    }

    @Test fun wholeDayLeaveBalancesRemainCompatible() {
        val balance = Gson().fromJson("""{"casual":12,"casualUsed":1,"sick":6,"sickUsed":0,"earned":6,"earnedUsed":0}""", LeaveBalance::class.java)
        assertEquals(12.0, balance.casual, 0.001)
        assertEquals(1.0, balance.casualUsed, 0.001)
    }

    @Test fun fractionalUsageAndOriginalRequestCountArePreserved() {
        val usage = Gson().fromJson("""{"success":true,"usedHours":1.5,"limitHours":4,"remainingHours":2.5,"usedRequests":1}""", PermissionUsageResponse::class.java)
        assertEquals(1.5, usage.usedHours!!, 0.001)
        assertEquals(2.5, usage.remainingHours!!, 0.001)
        assertEquals(1, usage.count)
    }

    @Test fun legacyCountAndWholeHoursStillDecode() {
        val usage = Gson().fromJson("""{"success":true,"totalHours":1,"limitHours":4,"count":2}""", PermissionUsageResponse::class.java)
        assertEquals(1.0, usage.totalHours!!, 0.001)
        assertEquals(2, usage.count)
    }

    @Test fun selectedDateShiftLookupUsesExistingAuthenticatedEndpoint() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setBody("""{"success":true,"date":"2026-11-02","shift":{"schedule":{"monday":{"isWorkDay":true,"startTime":"10:00","endTime":"19:00"}}}}"""))
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create()).build().create(ApiService::class.java)
            val response = api.getTodayShift("Bearer local-test", "test-staff", "2026-11-02")
            val request = server.takeRequest()
            assertEquals("/api/hr/shifts/today?staffId=test-staff&date=2026-11-02", request.path)
            assertEquals("Bearer local-test", request.getHeader("Authorization"))
            assertEquals("10:00", response.shift?.schedule?.monday?.startTime)
        } finally { server.shutdown() }
    }

    @Test fun permissionUsesUnchangedPayloadAnd201Success() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"success":true,"permissionId":"local-permission"}"""))
            val api = Retrofit.Builder().baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create()).build().create(ApiService::class.java)
            val response = api.applyPermission("Bearer local-test", ApplyPermissionRequest("2026-11-02", "10:00", "11:00", "Personal work"))
            val request = server.takeRequest()
            assertEquals("/api/hr/permissions/apply", request.path)
            assertEquals("POST", request.method)
            assertEquals("Bearer local-test", request.getHeader("Authorization"))
            val payload = JsonParser.parseString(request.body.readUtf8()).asJsonObject
            assertEquals(setOf("date", "fromTime", "toTime", "reason"), payload.keySet())
            assertEquals("10:00", payload["fromTime"].asString)
            assertTrue(response.success)
            assertEquals("local-permission", response.permissionId)
        } finally { server.shutdown() }
    }
}
