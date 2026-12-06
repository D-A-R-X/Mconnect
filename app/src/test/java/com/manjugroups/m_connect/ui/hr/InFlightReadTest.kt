package com.manjugroups.m_connect.ui.hr

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InFlightReadTest {
    @Test fun overlappingConsumersUseOneReadAndCompletedReadsAreFresh() = runTest {
        val broker = InFlightRead<String, Int>()
        val gate = CompletableDeferred<Int>()
        var calls = 0
        val readers = List(8) { backgroundScope.async {
            broker.read(backgroundScope, "same") { calls++; gate.await() }
        } }
        runCurrent()
        assertEquals(1, calls)
        gate.complete(7)
        assertEquals(List(8) { 7 }, readers.map { it.await() })
        assertEquals(9, broker.read(backgroundScope, "same") { calls++; 9 })
        assertEquals(2, calls)
    }

    @Test fun oneCancelledWaiterDoesNotCancelOtherConsumers() = runTest {
        val broker = InFlightRead<String, Int>()
        val gate = CompletableDeferred<Int>()
        var calls = 0
        val first = backgroundScope.async { broker.read(backgroundScope, "gps") { calls++; gate.await() } }
        val second = backgroundScope.async { broker.read(backgroundScope, "gps") { error("Duplicate GPS") } }
        runCurrent()
        first.cancelAndJoin()
        gate.complete(4)
        assertEquals(4, second.await())
        assertEquals(1, calls)
    }

    @Test fun retiredViewCancelsHardwareAndNewViewCanReadAgain() = runTest {
        val broker = InFlightRead<String, Int>()
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var stopped = false
        val reader = backgroundScope.async {
            broker.read(owner, "gps") { try { awaitCancellation() } finally { stopped = true } }
        }
        runCurrent()
        owner.cancel()
        runCurrent()
        assertTrue(stopped)
        assertTrue(runCatching { reader.await() }.exceptionOrNull() is CancellationException)
        assertEquals(5, broker.read(backgroundScope, "gps") { 5 })
    }

    @Test fun failureIsSharedButDoesNotPoisonNextAttemptOrAnotherKey() = runTest {
        val broker = InFlightRead<String, Int>()
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val readers = List(3) { backgroundScope.async { runCatching {
            broker.read(backgroundScope, "address") { calls++; gate.await(); throw java.io.IOException("synthetic") }
        } } }
        runCurrent()
        assertEquals(1, calls)
        assertEquals(6, broker.read(backgroundScope, "another-place") { 6 })
        gate.complete(Unit)
        assertTrue(readers.map { it.await().exceptionOrNull() }.all { it is java.io.IOException })
        assertEquals(8, broker.read(backgroundScope, "address") { calls++; 8 })
        assertEquals(2, calls)
    }

    @Test fun providerCancellationIsNotAnAutomaticRetryLoop() = runTest {
        val broker = InFlightRead<String, Int>()
        var calls = 0
        val failed = runCatching {
            broker.read(backgroundScope, "gps") { calls++; throw CancellationException("synthetic provider cancellation") }
        }
        assertTrue(failed.exceptionOrNull() is CancellationException)
        assertEquals(1, calls)
        assertEquals(3, broker.read(backgroundScope, "gps") { calls++; 3 })
        assertEquals(2, calls)
    }

    @Test fun failedReadDoesNotCancelTheOwningViewScope() = runTest {
        val broker = InFlightRead<String, Int>()
        val owner = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        try {
            val failed = runCatching { broker.read(owner, "lookup") { throw java.io.IOException("synthetic") } }
            assertTrue(failed.exceptionOrNull() is java.io.IOException)
            assertTrue("Read failure must not cancel its owner or sibling work", owner.isActive)
            assertEquals(2, broker.read(owner, "lookup") { 2 })
        } finally { owner.cancel() }
    }
}
