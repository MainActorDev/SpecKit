package io.github.mainactordev.speckit

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs a [FeatureSpec]: reduces intents one at a time and runs effects by their [EffectPolicy]
 * (port of the Swift `FeatureRuntime` actor).
 *
 * All engine work happens on [dispatcher], which must be serial and must always dispatch
 * (default: `Dispatchers.Default.limitedParallelism(1)`; on Android a screen may pass `Dispatchers.Main`).
 * `Dispatchers.Main.immediate` is refused: it would run an effect inside the reducer pass that started it.
 *
 * Effects are children of [parentScope]; cancelling it (for example `viewModelScope`) cancels them.
 * Compose screens read [state] with `collectAsStateWithLifecycle()`.
 */
class FeatureRuntime<State, Intent, Effect, Output, Dependencies>(
    spec: FeatureSpec<State, Intent, Effect, Output, Dependencies>,
    dependencies: Dependencies,
    parentScope: CoroutineScope,
    configuration: RuntimeConfiguration = RuntimeConfiguration(),
    initialState: State = spec.initialState,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    executor: FeatureEffectExecutor<Intent, Effect, Output, Dependencies>,
) {
    init {
        (dispatcher as? MainCoroutineDispatcher)?.let {
            require(it !== it.immediate) { "Use Dispatchers.Main, not Dispatchers.Main.immediate" }
        }
    }

    private val job: Job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job + dispatcher)

    private val mutableState = MutableStateFlow(initialState)
    private val mutableOutputs = MutableSharedFlow<Output>(
        extraBufferCapacity = 50,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Latest committed state. Equal consecutive states are conflated (StateFlow). */
    val state: StateFlow<State> = mutableState.asStateFlow()

    /** One-off outputs (navigation, toasts). Only active collectors receive them. */
    val outputs: SharedFlow<Output> = mutableOutputs.asSharedFlow()

    private val engine = FeatureEngine(
        spec = spec,
        initialState = initialState,
        dependencies = dependencies,
        configuration = configuration,
        executor = executor,
        launcher = scope,
        onState = { mutableState.value = it },
        onOutputs = { outputs -> outputs.forEach { mutableOutputs.tryEmit(it) } },
    )

    /** Reduces [intent] and schedules its effects; returns after the reducer pass. */
    suspend fun send(intent: Intent) {
        withContext(dispatcher) { engine.send(intent) }
    }

    /** Fire-and-forget [send], in call order. */
    fun dispatch(intent: Intent) {
        scope.launch { engine.send(intent) }
    }

    suspend fun currentState(): State = withContext(dispatcher) { engine.state }

    suspend fun currentEpoch(): Long = withContext(dispatcher) { engine.epoch }

    suspend fun journalSnapshot(): List<RuntimeJournalEntry<Intent, Effect>> =
        withContext(dispatcher) { engine.journalSnapshot() }

    /** Suspends until no effect, timer or queued effect is left (or the runtime is shut down). */
    suspend fun waitUntilIdle() {
        val waiter = withContext(dispatcher) { engine.idleWaiterOrNull() } ?: return
        waiter.await()
    }

    /** Cancels every effect and timer; later intents are ignored. */
    suspend fun shutdown() {
        withContext(dispatcher) {
            engine.shutdown()
            engine.resumeIdleWaitersIfNeeded()
        }
        job.cancel()
    }
}
