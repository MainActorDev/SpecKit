package io.github.mainactordev.speckit.testing

import io.github.mainactordev.speckit.RuntimeClock
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.time.Duration

/**
 * Test-controlled time source (port of the Swift `ManualRuntimeClock`). Sleepers wake only when
 * [advance] moves time past their deadline, in deadline order, then registration order.
 */
class ManualRuntimeClock(now: Duration = Duration.ZERO) {
    private class Sleeper(val deadline: Duration, val sequence: Long, val continuation: CancellableContinuation<Unit>)

    private val lock = Any()
    private var currentTime = now
    private var nextSequence = 0L
    private var nextId = 0L
    private val sleepers = HashMap<Long, Sleeper>()
    private val countWaiters = ArrayList<Pair<Int, CompletableDeferred<Unit>>>()

    val clock: RuntimeClock = RuntimeClock { sleep(it) }

    val now: Duration get() = synchronized(lock) { currentTime }

    val pendingSleeperCount: Int get() = synchronized(lock) { sleepers.size }

    fun advance(by: Duration) {
        val due = synchronized(lock) {
            currentTime += if (by.isNegative()) Duration.ZERO else by
            val ready = sleepers.entries
                .filter { it.value.deadline <= currentTime }
                .sortedWith(compareBy({ it.value.deadline }, { it.value.sequence }))
            ready.forEach { sleepers.remove(it.key) }
            ready.map { it.value }
        }
        due.forEach { it.continuation.resume(Unit) }
    }

    /** Suspends until at least [count] sleepers are waiting. */
    suspend fun waitForSleepers(count: Int = 1) {
        val waiter = synchronized(lock) {
            if (sleepers.size >= count) null else CompletableDeferred<Unit>().also { countWaiters.add(count to it) }
        }
        waiter?.await()
    }

    private suspend fun sleep(duration: Duration) {
        currentCoroutineContext().ensureActive()
        if (duration <= Duration.ZERO) return

        suspendCancellableCoroutine { continuation ->
            val (id, ready) = synchronized(lock) {
                val id = ++nextId
                sleepers[id] = Sleeper(currentTime + duration, ++nextSequence, continuation)
                val pending = sleepers.size
                val ready = countWaiters.filter { it.first <= pending }
                countWaiters.removeAll(ready)
                id to ready
            }
            continuation.invokeOnCancellation { synchronized(lock) { sleepers.remove(id) } }
            ready.forEach { it.second.complete(Unit) }
        }
    }
}
