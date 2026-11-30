package com.manjugroups.m_connect.ui.telecaller.mywork

import org.junit.Assert.*
import org.junit.Test

class LocalRecentOwnershipTest {
    private val a = DialerRecentOwner.create("staff-a", "https://API.test:443")!!
    private val b = DialerRecentOwner.create("staff-b", "https://api.test")!!
    private class Fake : RecentKeyValueStore {
        val values = mutableMapOf("modernDialerRecentCalls" to "untouched-legacy", "calls_current" to "unknown-legacy")
        var reads = 0; val writes = mutableListOf<String>()
        override fun read(key: String): String? { reads++; return values[key] }
        override fun write(key: String, value: String) { writes += key; values[key] = value }
    }
    private val call = MyWorkRecentCall("5550000000", "outgoing", "completed", 1, 2)

    @Test fun productionHooksCaptureOneIncomingOwnerDespiteDuplicateBeginAndAccountChange() {
        val storage = Fake(); val hooks = LocalRecentBridgeHooks(ScopedDialerRecentStore(storage))
        hooks.bind(a); hooks.registerBridge("nonce-a", a)
        assertTrue(hooks.beginIncoming("call-a", "nonce-a", registered = true))
        assertFalse(hooks.beginIncoming("duplicate", "nonce-a", registered = true))
        hooks.bind(b)
        assertTrue(hooks.finish("call-a", call.copy(direction = "incoming")))
        assertEquals(listOf(a.key), storage.writes)
        assertTrue(hooks.readCurrent()!!.isEmpty())
        assertFalse(hooks.finish("call-a", call))
        assertEquals(1, storage.writes.size)
    }

    @Test fun reusedOrLateRegistrationCannotAttributeAnotherStaffAndFreshNonceRecovers() {
        val storage = Fake(); val hooks = LocalRecentBridgeHooks(ScopedDialerRecentStore(storage))
        hooks.bind(a); hooks.registerBridge("nonce-a", a)
        hooks.bind(b); hooks.registerBridge("nonce-a", b)
        assertTrue(hooks.beginIncoming("ambiguous", "nonce-a", registered = true))
        assertFalse(hooks.finish("ambiguous", call))
        hooks.registerBridge("nonce-b", b)
        assertTrue(hooks.beginIncoming("late-old", "nonce-a", registered = true))
        assertFalse(hooks.finish("late-old", call))
        assertTrue(hooks.beginIncoming("current", "nonce-b", registered = true))
        assertTrue(hooks.finish("current", call))
        assertEquals(listOf(b.key), storage.writes)
    }

    @Test fun unknownCaptureAndUnknownRegistrationNeverUpgradeWhenOwnerLaterAppears() {
        val storage = Fake(); val hooks = LocalRecentBridgeHooks(ScopedDialerRecentStore(storage))
        hooks.bind(null); hooks.registerBridge("unknown", null)
        assertTrue(hooks.beginIncoming("unknown-call", "unknown", registered = true))
        hooks.bind(a); hooks.registerBridge("unknown", a)
        assertFalse(hooks.finish("unknown-call", call))
        assertTrue(hooks.beginIncoming("still-unknown", "unknown", registered = true))
        assertFalse(hooks.finish("still-unknown", call))
        hooks.registerBridge("fresh", a)
        assertTrue(hooks.beginIncoming("unregistered", "fresh", registered = false))
        assertFalse(hooks.finish("unregistered", call))
        hooks.bind(b)
        assertTrue(hooks.beginOutgoing("stale-initiator", a))
        assertFalse(hooks.finish("stale-initiator", call))
        assertTrue(storage.writes.isEmpty())
    }

    @Test fun missingNumberResetConsumesCaptureAndLateOldFinishCannotClearNewCapture() {
        val storage = Fake(); val hooks = LocalRecentBridgeHooks(ScopedDialerRecentStore(storage))
        hooks.bind(a); assertTrue(hooks.beginOutgoing("a", a))
        assertFalse(hooks.finish("a", null))
        assertNull(hooks.activeCaptureId)
        hooks.bind(b); assertTrue(hooks.beginOutgoing("b", b))
        assertFalse(hooks.finish("a", call))
        assertEquals("b", hooks.activeCaptureId)
        assertTrue(hooks.finish("b", call))
        assertEquals(listOf(b.key), storage.writes)
    }

    @Test fun logoutAndViewDismissDoNotChangeCapturedOwnerOrWriteUnknownHistory() {
        val storage = Fake(); val hooks = LocalRecentBridgeHooks(ScopedDialerRecentStore(storage))
        hooks.bind(a); hooks.registerBridge("nonce", a)
        hooks.beginOutgoing("call", a)
        // Screen dismissal / idle registration teardown does not reset per-call attribution.
        hooks.forgetBridge()
        hooks.bind(null) // production logout binds nil before its existing finish/cleanup
        assertNull(hooks.readCurrent())
        assertEquals("call", hooks.activeCaptureId)
        assertTrue(hooks.finish("call", call))
        assertEquals(listOf(a.key), storage.writes)
        assertNull(hooks.readCurrent())
    }

    @Test fun sameStaffTokenRenewalUsesStableOriginKeyAndOriginChangeNeverPublishesOldCalls() {
        val storage = Fake(); val hooks = LocalRecentBridgeHooks(ScopedDialerRecentStore(storage))
        hooks.bind(a); hooks.beginOutgoing("renewed", a)
        val sameStaff = DialerRecentOwner.create("staff-a", "https://api.test:443/")!!
        assertFalse(hooks.bind(sameStaff)) // tokens are never an input to the storage identity
        assertTrue(hooks.finish("renewed", call))
        assertEquals(1, hooks.readCurrent()!!.size)
        hooks.beginOutgoing("old-origin", a)
        hooks.bind(DialerRecentOwner.create("staff-a", "https://other.test"))
        assertTrue(hooks.finish("old-origin", call))
        assertTrue(hooks.readCurrent()!!.isEmpty())
        assertTrue(storage.writes.all { it == a.key })
    }

    @Test fun productionHookWritesOncePerCaptureBoundsTwentyAndNeverTouchesLegacyKeys() {
        val storage = Fake(); val hooks = LocalRecentBridgeHooks(ScopedDialerRecentStore(storage))
        hooks.bind(a)
        repeat(25) {
            assertTrue(hooks.beginOutgoing("call-$it", a))
            assertTrue(hooks.finish("call-$it", call.copy(startedAt = it + 1L)))
            assertFalse(hooks.finish("call-$it", call))
        }
        assertEquals(25, storage.writes.size)
        assertEquals(20, hooks.readCurrent()!!.size)
        assertEquals("untouched-legacy", storage.values["modernDialerRecentCalls"])
        assertEquals("unknown-legacy", storage.values["calls_current"])
        assertTrue(storage.writes.all { it == a.key })
    }

    @Test fun unavailableLocalStorageCannotInterruptCallFinishOrRetainAConsumedCapture() {
        val hooks = LocalRecentBridgeHooks(ScopedDialerRecentStore(object : RecentKeyValueStore {
            override fun read(key: String): String? = throw IllegalStateException("unavailable")
            override fun write(key: String, value: String) { error("unavailable") }
        }))
        hooks.bind(a); assertTrue(hooks.beginOutgoing("call", a))
        assertFalse(hooks.finish("call", call))
        assertNull(hooks.activeCaptureId)
        assertNull(hooks.readCurrent())
        assertTrue(hooks.beginOutgoing("next", a))
    }
    @Test fun immutableOwnerSurvivesLogoutAndLateFinishNeverPublishesToAnotherStaff() {
        val ledger = LocalRecentOwnership(); ledger.bind(a)
        assertTrue(ledger.begin("outgoing-a", a))
        assertFalse(ledger.begin("incoming-b", b))
        ledger.bind(null); ledger.bind(b)
        assertNull(ledger.finish("wrong-call"))
        val old = ledger.finish("outgoing-a")!!
        assertEquals(a, old.owner); assertFalse(old.publish)
        assertNull(ledger.finish("outgoing-a"))
        assertTrue(ledger.begin("incoming-b", b))
        assertTrue(ledger.finish("incoming-b")!!.publish)
        assertTrue(ledger.begin("incoming-unknown", null))
        assertNull(ledger.finish("incoming-unknown"))
        assertEquals(b, ledger.current)
    }
    @Test fun keysUseOnlyDurableStaffAndOriginAndLegacyBytesAreNeverReadOrMigrated() {
        assertEquals(a, DialerRecentOwner.create("staff-a", "https://api.test"))
        assertNotEquals(a, DialerRecentOwner.create("staff-a", "https://other.test"))
        for (origin in listOf("http://api.test", "https://user@api.test", "https://", "https://api.test:70000")) assertNull(DialerRecentOwner.create("staff-a", origin))
        assertNull(DialerRecentOwner.create(null, "https://api.test"))
        assertNull(DialerRecentOwner.create(" ", "https://api.test"))
        val storage = Fake(); val scoped = ScopedDialerRecentStore(storage)
        assertNull(scoped.read(null)); assertEquals(0, storage.reads)
        val call = MyWorkRecentCall("5550000000", "outgoing", "completed", 1, 2)
        assertFalse(scoped.append(null, call)); assertTrue(storage.writes.isEmpty())
        repeat(25) { assertTrue(scoped.append(a, call.copy(startedAt = it + 1L))) }
        assertEquals(20, scoped.read(a)!!.size); assertTrue(scoped.read(b)!!.isEmpty())
        assertEquals("untouched-legacy", storage.values["modernDialerRecentCalls"])
        assertEquals("unknown-legacy", storage.values["calls_current"])
        assertTrue(storage.writes.all { it == a.key })
        storage.values[b.key] = storage.values.getValue(a.key)
        assertNull(scoped.read(b)); assertFalse(scoped.append(b, call))
    }
}
