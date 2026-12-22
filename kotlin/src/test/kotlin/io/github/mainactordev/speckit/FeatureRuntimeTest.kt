package io.github.mainactordev.speckit

import io.github.mainactordev.speckit.testing.ManualRuntimeClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class FeatureRuntimeTest {
    private data class Counter(val value: Int = 0)

    private sealed interface Msg {
        data object Inc : Msg
        data class Load(val id: String) : Msg
        data class Loaded(val id: String) : Msg
    }

    private object CounterSpec : FeatureSpec<Counter, Msg, String, String, CompletableDeferred<Unit>> {
        override val initialState = Counter()
        override fun reduce(state: Counter, intent: Msg) = when (intent) {
            Msg.Inc -> Reduction(state.copy(value = state.value + 1), outputs = listOf("inc"))
            is Msg.Load -> Reduction<Counter, String, String>(state, effects = listOf(intent.id))
            is Msg.Loaded -> Reduction(state.copy(value = state.value + 10))
        }
        override fun policy(effect: String): EffectPolicy = EffectPolicy.Concurrent
    }

    private val waitForGate: FeatureEffectExecutor<Msg, String, String, CompletableDeferred<Unit>> = { id, gate ->
        gate.await()
        EffectFeedback(intents = listOf(Msg.Loaded(id)))
    }

    @Test
    fun reducerUpdatesStateFlowAndPublishesOutputs() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val runtime = FeatureRuntime(CounterSpec, CompletableDeferred(), scope, executor = waitForGate)
        val subscribed = CompletableDeferred<Unit>()
        val outputs = async(Dispatchers.Default) {
            runtime.outputs.onSubscription { subscribed.complete(Unit) }.take(2).toList()
        }
        withTimeout(2.seconds) { subscribed.await() }
        runtime.send(Msg.Inc)
        runtime.send(Msg.Inc)
        assertEquals(Counter(2), runtime.state.value)
        assertEquals(2L, runtime.currentEpoch())
        assertEquals(listOf("inc", "inc"), withTimeout(2.seconds) { outputs.await() })
        scope.cancel()
    }

    @Test
    fun waitUntilIdleWaitsForEffectFeedback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val runtime = FeatureRuntime(CounterSpec, gate, scope, executor = waitForGate)
        runtime.send(Msg.Load("a"))
        val idle = async { runtime.waitUntilIdle() }
        yield()
        assertFalse(idle.isCompleted)
        gate.complete(Unit)
        withTimeout(2.seconds) { idle.await() }
        assertEquals(Counter(10), runtime.currentState())
        scope.cancel()
    }

    @Test
    fun shutdownCancelsEffectsAndIgnoresLaterIntents() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val runtime = FeatureRuntime(CounterSpec, CompletableDeferred(), scope) { _, _ -> awaitCancellation() }
        runtime.send(Msg.Load("a"))
        runtime.shutdown()
        withTimeout(2.seconds) { runtime.waitUntilIdle() }
        runtime.send(Msg.Inc)
        assertEquals(Counter(0), runtime.state.value)
        scope.cancel()
    }

    @Test
    fun parentScopeCancellationCancelsEffects() = runBlocking {
        val scope = CoroutineScope(SupervisorJob())
        val cancelled = CompletableDeferred<Unit>()
        val runtime = FeatureRuntime(CounterSpec, CompletableDeferred(), scope) { _, _ ->
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        runtime.send(Msg.Load("a"))
        scope.cancel()
        withTimeout(2.seconds) { cancelled.await() }
    }

    @Test
    fun journalKeepsTheNewestEntriesUpToCapacity() {
        val journal = RuntimeJournal<String, String>(capacity = 2)
        journal.append(RuntimeJournalEvent.StateCommitted(1))
        journal.append(RuntimeJournalEvent.StateCommitted(2))
        journal.append(RuntimeJournalEvent.StateCommitted(3))
        assertEquals(listOf(2L, 3L), journal.snapshot().map { (it.event as RuntimeJournalEvent.StateCommitted).epoch })
    }

    @Test
    fun manualClockWakesSleepersInDeadlineOrder() = runBlocking {
        val clock = ManualRuntimeClock()
        val woke = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob())
        scope.launch(Dispatchers.Unconfined) { clock.clock.sleep(200.milliseconds); synchronized(woke) { woke += "b" } }
        scope.launch(Dispatchers.Unconfined) { clock.clock.sleep(100.milliseconds); synchronized(woke) { woke += "a" } }
        withTimeout(2.seconds) { clock.waitForSleepers(2) }
        clock.advance(150.milliseconds)
        assertEquals(listOf("a"), synchronized(woke) { woke.toList() })
        clock.advance(50.milliseconds)
        assertEquals(listOf("a", "b"), synchronized(woke) { woke.toList() })
        scope.cancel()
    }

    @Test(expected = IllegalArgumentException::class)
    fun journalCapacityMustBePositive() {
        RuntimeConfiguration(journalCapacity = 0)
    }

    @Test
    fun reduceResultHelpersCompose() {
        val r = ReduceResult(listOf(1), listOf("a")).merged(ReduceResult(listOf(2), listOf("b")))
        assertEquals(ReduceResult(listOf("1", "2"), listOf("A", "B")), r.map({ it.toString() }, { it.uppercase() }))
        assertTrue(EffectFeedback.none<Int, Int>().intents.isEmpty())
    }
}
