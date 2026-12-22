package io.github.mainactordev.speckit

import kotlin.time.Duration

/** Identifies a group of effects that share a keyed policy. */
@JvmInline
value class EffectKey(val rawValue: String) {
    override fun toString(): String = rawValue
}

/** Whether feedback scheduled in an older epoch is still applied. */
enum class StaleEffectStrategy { DROP, ACCEPT }

/** How an effect is scheduled relative to others with the same key. */
sealed class EffectPolicy {
    abstract val key: EffectKey?

    /** Runs immediately, alongside everything else. */
    data object Concurrent : EffectPolicy() {
        override val key: EffectKey? = null
    }

    /** Every submission runs; only the newest submission's feedback is applied. */
    data class Latest(override val key: EffectKey) : EffectPolicy()

    /** Runs one at a time per key, in submission order. */
    data class Queue(override val key: EffectKey) : EffectPolicy()

    /** Dropped when an effect with the same key is still running. */
    data class DropIfRunning(override val key: EffectKey) : EffectPolicy()

    /** Cancels the running effect with the same key, then runs. */
    data class Restartable(override val key: EffectKey) : EffectPolicy()

    /** Runs after [delay] without a newer submission for the same key. */
    data class Debounce(override val key: EffectKey, val delay: Duration) : EffectPolicy()
}

/** Why the runtime discarded an effect or its feedback. [wireName] matches the Swift raw value. */
enum class PolicyDropReason(val wireName: String) {
    ALREADY_RUNNING("alreadyRunning"),
    STALE_EPOCH("staleEpoch"),
    SUPERSEDED_BY_LATEST("supersededByLatest"),
}
