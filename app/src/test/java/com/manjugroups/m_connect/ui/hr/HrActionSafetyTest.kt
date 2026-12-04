package com.manjugroups.m_connect.ui.hr

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import com.google.gson.Gson
import com.manjugroups.m_connect.network.*
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class HrActionSafetyTest(private val leave: Boolean) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "leave={0}")
        fun features() = listOf(arrayOf(true), arrayOf(false))
    }
    private val dispatcher = StandardTestDispatcher()
    private class HoldingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        private var hold = false
        private var held: Pair<CoroutineContext, Runnable>? = null
        fun holdNext() { check(held == null); hold = true }
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (hold) { hold = false; held = context to block } else delegate.dispatch(context, block)
        }
        fun release() {
            val (context, block) = checkNotNull(held)
            held = null
            delegate.dispatch(context, block)
        }
    }
    private val mainDispatcher = HoldingDispatcher(dispatcher)
    private val store = ViewModelStore()
    private val gate = CompletableDeferred<Unit>()
    private val actions = mutableListOf<String>()
    private val reads = mutableListOf<String>()
    private var subject = "actor-a"
    private var primaryToken: String? = "Bearer A"
    private var primaryActor: String? = "actor-a"
    private var viewEpoch = 0
    private var viewActive = true
    private val gson = Gson()
    private lateinit var vm: ViewModel
    @Suppress("UNCHECKED_CAST")
    private val api = Proxy.newProxyInstance(ApiService::class.java.classLoader, arrayOf(ApiService::class.java)) { _, method, args ->
        val call: suspend () -> Any? = {
            val token = args!![0] as String
            val owner = subject
            when (method.name) {
                "getMyLeaves", "getMyPermissions" -> {
                    reads += token
                    val field = if (leave) "leaves" else "permissions"
                    val json = """{"success":true,"$field":[{"_id":"own-$owner","staffId":"$owner","status":"pending","fromDate":"2999-01-01"}]}"""
                    if (leave) gson.fromJson(json, MyLeavesResponse::class.java) else gson.fromJson(json, MyPermissionsResponse::class.java)
                }
                "getPendingLeaveApprovals", "getPendingPermissionApprovals" -> {
                    val field = if (leave) "leaves" else "permissions"
                    val json = """{"success":true,"$field":[{"_id":"other","staffId":"someone-else","status":"pending","pendingWithStaffId":"$owner"}]}"""
                    if (leave) gson.fromJson(json, MyLeavesResponse::class.java) else gson.fromJson(json, MyPermissionsResponse::class.java)
                }
                "getPolicy" -> gson.fromJson("""{"success":true,"policy":{}}""", PolicyResponse::class.java)
                "getLeaveBalance" -> gson.fromJson("""{"success":true,"balance":{}}""", LeaveBalanceResponse::class.java)
                "getPermissionUsage" -> gson.fromJson("""{"success":true,"usedHours":0,"limitHours":4}""", PermissionUsageResponse::class.java)
                else -> { actions += method.name; gate.await(); SimpleResponse(true) }
            }
        }
        call.startCoroutineUninterceptedOrReturn(args!!.last() as Continuation<Any?>)
    } as ApiService
    @Before fun setup() { Dispatchers.setMain(mainDispatcher); vm = if (leave) LeavesViewModel(api) else PermissionsViewModel(api); store.put("hr", vm) }
    @After fun cleanup() { store.clear(); Dispatchers.resetMain() }
    private fun load(token: String, actor: String) {
        subject = actor
        primaryToken = token
        primaryActor = actor
        when (val model = vm) {
            is LeavesViewModel -> model.load(token, false, canViewAll = true, selfStaffId = actor)
            is PermissionsViewModel -> model.load(token, false, canViewAll = true, selfStaffId = actor)
        }
    }
    private fun approve(id: String) { when (val model = vm) {
        is LeavesViewModel -> model.approveLeave("Bearer A", id, false, admission())
        is PermissionsViewModel -> model.approvePermission("Bearer A", id, false, admission())
    } }
    private fun reject(id: String) { when (val model = vm) {
        is LeavesViewModel -> model.rejectLeave("Bearer A", id, "Synthetic reason", false, admission())
        is PermissionsViewModel -> model.rejectPermission("Bearer A", id, "Synthetic reason", false, admission())
    } }
    private fun cancel(id: String) { when (val model = vm) {
        is LeavesViewModel -> model.cancelLeave("Bearer A", id, false, admission())
        is PermissionsViewModel -> model.cancelPermission("Bearer A", id, false, admission())
    } }
    private fun admission(): () -> Boolean {
        val token = primaryToken
        val actor = primaryActor
        val epoch = viewEpoch
        return { viewActive && viewEpoch == epoch && primaryToken == token && primaryActor == actor }
    }
    @Test fun sameRowActionsShareOneGuardAndLateAResponseCannotReloadB() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        approve("other"); reject("other"); cancel("own-actor-a")
        cancel("other"); approve("own-actor-a")
        runCurrent()
        assertEquals(2, actions.size)
        load("Bearer B", "actor-b"); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(1, reads.count { it == "Bearer A" })
        assertEquals(1, reads.count { it == "Bearer B" })
    }
    @Test fun changingAccountBeforeDispatchSendsNoOldOrNewActorMutation() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        approve("other")
        load("Bearer B", "actor-b"); runCurrent()
        assertTrue(actions.isEmpty())
    }
    @Test fun sameTokenSubjectChangeBeforeDispatchCannotMutateTheNewSubjectRow() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        approve("other")
        load("Bearer A", "actor-b"); runCurrent()
        assertTrue(actions.isEmpty())
    }
    @Test fun sameTokenSubjectChangeAfterDispatchCannotReloadTheNewSubject() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        approve("other"); runCurrent()
        assertEquals(1, actions.size)
        load("Bearer A", "actor-b"); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(2, reads.size)
    }
    @Test fun primarySessionChangesBeforeDispatchWithoutViewModelReload() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        approve("other")
        primaryToken = "Bearer B"; primaryActor = "actor-b"
        runCurrent(); gate.complete(Unit); runCurrent()
        assertTrue(actions.isEmpty())
    }
    @Test fun primarySessionChangesDuringRequestWithoutViewModelReload() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        approve("other"); runCurrent()
        assertEquals(1, actions.size)
        primaryToken = "Bearer B"; primaryActor = "actor-b"
        gate.complete(Unit); runCurrent()
        assertEquals(1, reads.size)
    }
    @Test fun queuedWorkCannotReviveAfterOwnerAtoBtoA() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        mainDispatcher.holdNext(); approve("other")
        load("Bearer B", "actor-b"); runCurrent()
        load("Bearer A", "actor-a"); runCurrent()
        mainDispatcher.release(); runCurrent(); gate.complete(Unit); runCurrent()
        assertTrue(actions.isEmpty())
    }
    @Test fun oldResponseCannotReviveAfterOwnerAtoBtoA() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        approve("other"); runCurrent()
        load("Bearer B", "actor-b"); runCurrent()
        load("Bearer A", "actor-a"); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(2, reads.count { it == "Bearer A" })
    }
    @Test fun retiredViewCannotDispatchQueuedWork() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        approve("other"); viewActive = false; viewEpoch++
        runCurrent(); gate.complete(Unit); runCurrent()
        assertTrue(actions.isEmpty())
        viewActive = true // New view and new explicit intent use the new receipt.
        approve("other"); runCurrent()
        assertEquals(1, actions.size)
        assertEquals(2, reads.size)
    }
    @Test fun retiredViewCannotReloadAfterResponse() = runTest(dispatcher) {
        load("Bearer A", "actor-a"); runCurrent()
        approve("other"); runCurrent()
        viewActive = false; viewEpoch++
        gate.complete(Unit); runCurrent()
        assertEquals(1, reads.size)
    }
    @Test fun sameOwnerReloadKeepsAnActiveViewsIntentValid() = runTest(dispatcher) {
        val messages = mutableListOf<String>()
        val events = when (val model = vm) {
            is LeavesViewModel -> model.event
            is PermissionsViewModel -> model.event
            else -> error("Unknown model")
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            events.collect { notice -> notice.deliver { messages += it } }
        }
        load("Bearer A", "actor-a"); runCurrent()
        mainDispatcher.holdNext(); approve("other")
        load("Bearer A", "actor-a"); runCurrent()
        mainDispatcher.release(); runCurrent()
        assertEquals(1, actions.size)
        gate.complete(Unit); runCurrent()
        assertEquals(3, reads.size)
        assertEquals(1, messages.size)
    }
    @Test fun noticeDeliveryRechecksOwnershipAndSuspendedEmitCannotRefreshB() = runTest(dispatcher) {
        val notices = mutableListOf<HrUiEvent>()
        val events = when (val model = vm) {
            is LeavesViewModel -> model.event
            is PermissionsViewModel -> model.event
            else -> error("Unknown model")
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            events.collect {
                notices += it
                load("Bearer B", "actor-b") // Event delivery precedes the emitter's continuation.
            }
        }
        load("Bearer A", "actor-a"); runCurrent()
        approve("other"); runCurrent()
        gate.complete(Unit); runCurrent()
        assertEquals(1, notices.size)
        assertEquals(1, reads.count { it == "Bearer B" })
        val delivered = mutableListOf<String>()
        notices.single().deliver { delivered += it }
        assertTrue(delivered.isEmpty())
    }
}
