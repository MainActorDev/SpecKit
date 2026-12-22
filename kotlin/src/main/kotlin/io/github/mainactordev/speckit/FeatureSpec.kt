package io.github.mainactordev.speckit

import kotlin.time.Duration

/**
 * Declarative contract for runtime-managed state machines (Kotlin port of SpecKit's Swift `FeatureSpec`).
 *
 * A spec defines the state model, incoming intents, asynchronous effects (as data), one-off outputs
 * and the dependencies effect execution needs. The runtime runs [reduce] one intent at a time and runs
 * effects according to [policy].
 *
 * Swift's `reduce(state: inout State, intent:)` becomes a pure function returning the next state
 * together with the scheduled effects and outputs ([Reduction]).
 */
interface FeatureSpec<State, Intent, Effect, Output, Dependencies> {
    /** Starting state used when the runtime is created. */
    val initialState: State

    /** Pure reducer step: next state, effects to schedule and outputs to publish. */
    fun reduce(state: State, intent: Intent): Reduction<State, Effect, Output>

    /** Scheduling policy for each effect instance. */
    fun policy(effect: Effect): EffectPolicy

    /** Whether feedback from an effect scheduled in an older epoch is still applied. Default: drop. */
    fun staleStrategy(effect: Effect): StaleEffectStrategy = StaleEffectStrategy.DROP

    /** Optional error-to-intent mapper for reducer-driven recovery. Default: ignore errors. */
    fun mapEffectError(error: Throwable, effect: Effect): Intent? = null
}

/** Runs an effect and returns feedback that can emit follow-up intents and outputs. */
typealias FeatureEffectExecutor<Intent, Effect, Output, Dependencies> =
    suspend (effect: Effect, dependencies: Dependencies) -> EffectFeedback<Intent, Output>

/** Result of a reducer pass: effects to schedule and outputs to publish. */
data class ReduceResult<out Effect, out Output>(
    val effects: List<Effect> = emptyList(),
    val outputs: List<Output> = emptyList(),
) {
    fun <E2, O2> map(effect: (Effect) -> E2, output: (Output) -> O2): ReduceResult<E2, O2> =
        ReduceResult(effects.map(effect), outputs.map(output))

    fun <E2> mapEffects(transform: (Effect) -> E2): ReduceResult<E2, Output> =
        ReduceResult(effects.map(transform), outputs)

    fun <O2> mapOutputs(transform: (Output) -> O2): ReduceResult<Effect, O2> =
        ReduceResult(effects, outputs.map(transform))

    companion object {
        fun <E, O> none(): ReduceResult<E, O> = ReduceResult()
    }
}

fun <E, O> ReduceResult<E, O>.merged(other: ReduceResult<E, O>): ReduceResult<E, O> =
    ReduceResult(effects + other.effects, outputs + other.outputs)

/** Next state plus the reducer's [ReduceResult]. */
data class Reduction<out State, out Effect, out Output>(
    val state: State,
    val result: ReduceResult<Effect, Output> = ReduceResult(),
) {
    constructor(state: State, effects: List<Effect> = emptyList(), outputs: List<Output> = emptyList()) :
        this(state, ReduceResult(effects, outputs))
}

/** Feedback from an effect: follow-up intents and outputs. */
data class EffectFeedback<out Intent, out Output>(
    val intents: List<Intent> = emptyList(),
    val outputs: List<Output> = emptyList(),
) {
    fun <I2, O2> map(intent: (Intent) -> I2, output: (Output) -> O2): EffectFeedback<I2, O2> =
        EffectFeedback(intents.map(intent), outputs.map(output))

    fun <I2> mapIntents(transform: (Intent) -> I2): EffectFeedback<I2, Output> =
        EffectFeedback(intents.map(transform), outputs)

    fun <O2> mapOutputs(transform: (Output) -> O2): EffectFeedback<Intent, O2> =
        EffectFeedback(intents, outputs.map(transform))

    companion object {
        fun <I, O> none(): EffectFeedback<I, O> = EffectFeedback()
    }
}

/** Runtime settings. */
data class RuntimeConfiguration(
    val journalCapacity: Int = 300,
    val clock: RuntimeClock = RuntimeClock.LIVE,
) {
    init {
        require(journalCapacity >= 1) { "journalCapacity must be at least 1" }
    }
}

/** Time source used for debounce. Tests inject [io.github.mainactordev.speckit.testing.ManualRuntimeClock]. */
fun interface RuntimeClock {
    suspend fun sleep(duration: Duration)

    companion object {
        val LIVE: RuntimeClock = RuntimeClock { duration ->
            kotlinx.coroutines.delay(if (duration.isNegative()) Duration.ZERO else duration)
        }

        /** Returns after one yield; useful when debounce timing does not matter in a test. */
        val IMMEDIATE: RuntimeClock = RuntimeClock { kotlinx.coroutines.yield() }
    }
}
