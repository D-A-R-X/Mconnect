package com.manjugroups.m_connect.ui.hr

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

/** Shares only concurrent work. Its owner scope, not any single waiter, owns
 * cancellation. No completed value is cached and no failed request is retried. */
internal class InFlightRead<Key : Any, Value> {
    private class Entry<Value>(val owner: CoroutineScope, val work: Deferred<Result<Value>>)
    private val pending = ConcurrentHashMap<Key, Entry<Value>>()

    suspend fun read(scope: CoroutineScope, key: Key, fetch: suspend () -> Value): Value {
        while (true) {
            currentCoroutineContext().ensureActive()
            val proposed = scope.async(start = CoroutineStart.LAZY) {
                try {
                    Result.success(fetch())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    // Forward failure to consumers, not to the owner Job.
                    // A failed geocoder must not cancel sibling UI work.
                    Result.failure(failure)
                }
            }
            val mine = Entry(scope, proposed)
            val existing = pending.putIfAbsent(key, mine)
            val entry = existing ?: mine
            val active = entry.work
            if (existing == null) {
                proposed.invokeOnCompletion { pending.remove(key, mine) }
                proposed.start()
            } else {
                proposed.cancel()
            }
            try {
                return active.await().getOrThrow()
            } catch (cancelled: CancellationException) {
                // A new view may arrive while the old owner's cancellation is
                // retiring its entry. It can elect one fresh owner, not fan out.
                if (entry.owner === scope || entry.owner.isActive || !scope.isActive ||
                    !currentCoroutineContext().isActive || !active.isCancelled) throw cancelled
                pending.remove(key, entry)
            }
        }
    }
}
