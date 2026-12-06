package com.manjugroups.m_connect.ui.hr

import androidx.lifecycle.ViewModelStore
import com.manjugroups.m_connect.network.*
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Controlled network suspension, not wall-clock performance assertions. */
@OptIn(ExperimentalCoroutinesApi::class)
class AttendanceLoadingPerformanceTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private var todayRead: suspend () -> AttendanceTodayResponse = { today(true) }
    private var sessionsRead: suspend () -> DaySessionsResponse = { DaySessionsResponse(true) }
    private var monthRead: suspend () -> MyAttendanceResponse = { MyAttendanceResponse(true, 0, emptyList()) }
    @Suppress("UNCHECKED_CAST")
    private val api = Proxy.newProxyInstance(ApiService::class.java.classLoader, arrayOf(ApiService::class.java)) { _, method, args ->
        val block: suspend () -> Any? = {
            when (method.name) {
                "getMyAttendanceToday" -> todayRead()
                "getDaySessions" -> sessionsRead()
                "getMyAttendance" -> monthRead()
                else -> error("Unexpected read/write ${method.name}")
            }
        }
        block.startCoroutineUninterceptedOrReturn(args!!.last() as Continuation<Any?>)
    } as ApiService
    private val geo = Proxy.newProxyInstance(GeoTrackApi::class.java.classLoader, arrayOf(GeoTrackApi::class.java)) { _, method, _ ->
        error("Attendance loading must not mutate tracking: ${method.name}")
    } as GeoTrackApi
    private lateinit var vm: AttendanceFlowViewModel

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        vm = AttendanceFlowViewModel(api, geo)
        store.put("attendance", vm)
    }
    @After fun cleanup() {
        store.clear()
        // A failed suspension assertion can leave the ViewModel's cancellation
        // scheduled. Drain it before another test uses the shared read broker.
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test fun todayIsVisibleWhileOptionalMonthIsStillPending() = runTest(dispatcher) {
        val month = CompletableDeferred<MyAttendanceResponse>()
        monthRead = { month.await() }
        vm.loadTodayAttendance("Bearer owner-a")
        runCurrent()
        assertTrue("Monthly history must not gate today's clock", vm.uiState.value.hasLoaded)
        assertTrue(vm.uiState.value.isClockedIn)
        assertFalse(vm.uiState.value.isLoading)
        assertTrue("Unknown monthly totals must stay unknown", vm.uiState.value.payPeriodLabel.isBlank())
        month.complete(MyAttendanceResponse(true, 0, emptyList()))
        runCurrent()
        assertTrue(vm.uiState.value.isClockedIn)
        assertTrue("A successful zero-month result is known", vm.uiState.value.payPeriodLabel.isNotBlank())
    }

    @Test fun sessionsStartsWithoutWaitingForTodayResponse() = runTest(dispatcher) {
        val response = CompletableDeferred<AttendanceTodayResponse>()
        todayRead = { response.await() }
        var sessionsStarted = false
        sessionsRead = { sessionsStarted = true; DaySessionsResponse(true) }
        vm.loadTodayAttendance("Bearer owner-a")
        runCurrent()
        assertTrue("Independent clock reads must overlap", sessionsStarted)
        response.complete(today(false))
        runCurrent()
        assertTrue(vm.uiState.value.hasLoaded)
    }

    @Test fun delayedOlderMonthCannotRepublishOlderClockState() = runTest(dispatcher) {
        val oldMonth = CompletableDeferred<MyAttendanceResponse>()
        var reads = 0
        monthRead = { if (++reads == 1) oldMonth.await() else MyAttendanceResponse(true, 0, emptyList()) }
        vm.loadTodayAttendance("Bearer owner-a")
        runCurrent()
        todayRead = { today(false) }
        vm.loadTodayAttendance("Bearer owner-a")
        runCurrent()
        assertFalse(vm.uiState.value.isClockedIn)
        oldMonth.complete(MyAttendanceResponse(true, 0, emptyList()))
        runCurrent()
        assertFalse("Old optional data must not restore a previous clock", vm.uiState.value.isClockedIn)
    }

    @Test fun optionalMonthFailureDoesNotDiscardSuccessfulToday() = runTest(dispatcher) {
        monthRead = { throw java.io.IOException("Synthetic monthly failure") }
        vm.loadTodayAttendance("Bearer owner-a")
        runCurrent()
        assertTrue(vm.uiState.value.hasLoaded)
        assertTrue(vm.uiState.value.isClockedIn)
        assertFalse(vm.uiState.value.isLoading)
        assertTrue("A failed optional summary is not a confirmed zero", vm.uiState.value.payPeriodLabel.isBlank())
    }

    @Test fun repeatedRefreshesShareTheSamePendingMonthWithoutHoldingToday() = runTest(dispatcher) {
        val month = CompletableDeferred<MyAttendanceResponse>()
        var calls = 0
        monthRead = { calls++; month.await() }
        vm.loadTodayAttendance("Bearer owner-a")
        runCurrent()
        vm.loadTodayAttendance("Bearer owner-a")
        runCurrent()
        assertTrue(vm.uiState.value.hasLoaded)
        assertFalse(vm.uiState.value.isLoading)
        assertEquals("Same-owner and period refresh must not start another monthly request", 1, calls)
        month.complete(MyAttendanceResponse(true, 0, emptyList()))
        runCurrent()
        assertTrue(vm.uiState.value.payPeriodLabel.isNotBlank())
    }

    private fun today(open: Boolean) = AttendanceTodayResponse(true,
        if (!open) null else AttendanceData(
            totalMinutes = 30, hasOpenSession = true,
            firstPunchIn = "2026-12-04T09:00:00+05:30", lastPunchOut = null,
            sessions = emptyList(), status = "present",
        ))
}
