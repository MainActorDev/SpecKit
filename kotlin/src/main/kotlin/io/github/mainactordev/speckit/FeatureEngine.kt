package io.github.mainactordev.speckit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * The shared state machine behind [FeatureRuntime] (port of the Swift `FeatureEngine`).
 *
 * Isolation contract: every member is called on the runtime's serial dispatcher. Effects are launched
 * on [launcher], whose dispatcher is that same serial dispatcher, so the engine never needs a lock.
 */
internal class FeatureEngine<State, Intent, Effect, Output, Dependencies>(
    private val spec: FeatureSpec<State, Intent, Effect, Output, Dependencies>,
    initialState: State,
    private val dependencies: Dependencies,
    configuration: RuntimeConfiguration,
    private val executor: FeatureEffectExecutor<Intent, Effect, Output, Dependencies>,
    private val launcher: CoroutineScope,
    private val onState: (State) -> Unit,
    private val onOutputs: (List<Output>) -> Unit,
) {
    private class Scheduled<Effect>(val effect: Effect, val originEpoch: Long, val latestGeneration: Long?)

    private sealed interface TaskKind {
        data class RunEffect(val key: EffectKey?, val policy: EffectPolicy) : TaskKind
        data class DebounceTimer(val key: EffectKey) : TaskKind
    }

    var state: State = initialState
        private set
    var epoch: Long = 0
        private set
    var isShutDown: Boolean = false
        private set

    private val clock = configuration.clock
    private val journal = RuntimeJournal<Intent, Effect>(configuration.journalCapacity)

    private var nextToken = 0L
    private val latestGenerationByKey = HashMap<EffectKey, Long>()
    private val runningTokenByKey = HashMap<EffectKey, Long>()
    private val debounceTokenByKey = HashMap<EffectKey, Long>()
    private val queuedByKey = HashMap<EffectKey, ArrayDeque<Scheduled<Effect>>>()
    private val kindsByToken = HashMap<Long, TaskKind>()
    private val jobsByToken = HashMap<Long, Job>()
    private val idleWaiters = ArrayList<CompletableDeferred<Unit>>()

    val isIdle: Boolean
        get() = kindsByToken.isEmpty() && queuedByKey.values.none { it.isNotEmpty() }

    fun journalSnapshot(): List<RuntimeJournalEntry<Intent, Effect>> = journal.snapshot()

    fun send(intent: Intent) {
        if (isShutDown) return

        journal.append(RuntimeJournalEvent.IntentReceived(intent))
        val reduction = spec.reduce(state, intent)

        epoch += 1
        state = reduction.state
        journal.append(RuntimeJournalEvent.StateCommitted(epoch))
        onState(reduction.state)
        recordOutputs(reduction.result.outputs)

        for (effect in reduction.result.effects) {
            schedule(effect, epoch)
        }

        resumeIdleWaitersIfNeeded()
    }

    fun shutdown() {
        if (isShutDown) return
        isShutDown = true
        val jobs = jobsByToken.values.toList()
        jobsByToken.clear()
        jobs.forEach { it.cancel() }
    }

    /** Returns null when already idle (or shut down); otherwise a waiter completed on the next idle. */
    fun idleWaiterOrNull(): CompletableDeferred<Unit>? {
        if (isShutDown || isIdle) return null
        return CompletableDeferred<Unit>().also { idleWaiters.add(it) }
    }

    fun resumeIdleWaitersIfNeeded() {
        if (!(isShutDown || isIdle) || idleWaiters.isEmpty()) return
        val waiters = idleWaiters.toList()
        idleWaiters.clear()
        waiters.forEach { it.complete(Unit) }
    }

    private fun recordOutputs(outputs: List<Output>) {
        if (outputs.isEmpty()) return
        journal.append(RuntimeJournalEvent.OutputPublished(outputs.size))
        onOutputs(outputs)
    }

    private fun schedule(effect: Effect, originEpoch: Long) {
        val policy = spec.policy(effect)
        journal.append(RuntimeJournalEvent.EffectScheduled(effect, policy, originEpoch))
        val scheduled = Scheduled(effect, originEpoch, null)

        when (policy) {
            EffectPolicy.Concurrent -> launchEffect(scheduled, policy)

            is EffectPolicy.Latest -> {
                // Every submission increments the generation; only the newest generation's feedback is applied.
                val generation = (latestGenerationByKey[policy.key] ?: 0L) + 1
                latestGenerationByKey[policy.key] = generation
                launchEffect(Scheduled(effect, originEpoch, generation), policy)
            }

            is EffectPolicy.Queue -> {
                queuedByKey.getOrPut(policy.key) { ArrayDeque() }.addLast(scheduled)
                if (runningTokenByKey[policy.key] == null) startNextQueued(policy.key)
            }

            is EffectPolicy.DropIfRunning -> {
                if (runningTokenByKey[policy.key] != null) {
                    journal.append(RuntimeJournalEvent.EffectDropped(effect, PolicyDropReason.ALREADY_RUNNING))
                    return
                }
                launchEffect(scheduled, policy)
            }

            is EffectPolicy.Restartable -> {
                runningTokenByKey[policy.key]?.let { cancelManagedTask(it) }
                launchEffect(scheduled, policy)
            }

            is EffectPolicy.Debounce -> {
                debounceTokenByKey[policy.key]?.let { cancelManagedTask(it) }
                launchDebounceTimer(scheduled, policy.key, policy.delay)
            }
        }
    }

    private fun startNextQueued(key: EffectKey) {
        if (runningTokenByKey[key] != null) return
        val queue = queuedByKey[key]
        if (queue == null || queue.isEmpty()) {
            queuedByKey.remove(key)
            return
        }
        val next = queue.removeFirst()
        if (queue.isEmpty()) queuedByKey.remove(key)
        launchEffect(next, EffectPolicy.Queue(key))
    }

    private fun launchDebounceTimer(scheduled: Scheduled<Effect>, key: EffectKey, delay: Duration) {
        val token = ++nextToken
        val normalized = if (delay.isNegative()) Duration.ZERO else delay
        kindsByToken[token] = TaskKind.DebounceTimer(key)
        debounceTokenByKey[key] = token

        // ATOMIC: like a Swift Task, the coroutine runs even if cancelled before it starts.
        val job = launcher.launch(start = CoroutineStart.ATOMIC) {
            val fired = try {
                clock.sleep(normalized)
                true
            } catch (e: CancellationException) {
                false
            }
            // A timer replaced or cancelled while waiting must not launch its effect.
            if (fired && kindsByToken[token] != null) {
                if (debounceTokenByKey[key] == token) debounceTokenByKey.remove(key)
                launchEffect(scheduled, EffectPolicy.Debounce(key, normalized))
            }
            completeTask(token)
        }
        registerJob(token, job)
    }

    private fun launchEffect(scheduled: Scheduled<Effect>, policy: EffectPolicy) {
        val token = ++nextToken
        policy.key?.let { runningTokenByKey[it] = token }
        kindsByToken[token] = TaskKind.RunEffect(policy.key, policy)

        val job = launcher.launch(start = CoroutineStart.ATOMIC) {
            runEffect(scheduled, token, policy)
        }
        registerJob(token, job)
    }

    private fun registerJob(token: Long, job: Job) {
        if (isShutDown) {
            job.cancel()
            return
        }
        if (kindsByToken.containsKey(token)) jobsByToken[token] = job
    }

    private suspend fun runEffect(scheduled: Scheduled<Effect>, token: Long, policy: EffectPolicy) {
        val effect = scheduled.effect
        val originEpoch = scheduled.originEpoch
        journal.append(RuntimeJournalEvent.EffectStarted(effect, originEpoch))

        try {
            val feedback = executor(effect, dependencies)

            if (!currentCoroutineContext().isActive) {
                journal.append(RuntimeJournalEvent.EffectCancelled(effect))
                completeTask(token)
                return
            }

            val reason = dropReason(scheduled, policy)
            if (reason != null) {
                journal.append(RuntimeJournalEvent.EffectDropped(effect, reason))
                completeTask(token)
                return
            }

            releaseKeyBeforeFeedback(token, policy)
            recordOutputs(feedback.outputs)
            for (intent in feedback.intents) send(intent)

            journal.append(RuntimeJournalEvent.EffectCompleted(effect, originEpoch))
        } catch (e: CancellationException) {
            journal.append(RuntimeJournalEvent.EffectCancelled(effect))
        } catch (e: Throwable) {
            journal.append(RuntimeJournalEvent.EffectFailed(effect, e.toString()))
            releaseKeyBeforeFeedback(token, policy)
            spec.mapEffectError(e, effect)?.let { send(it) }
        }

        completeTask(token)
    }

    private fun dropReason(scheduled: Scheduled<Effect>, policy: EffectPolicy): PolicyDropReason? {
        if (spec.staleStrategy(scheduled.effect) == StaleEffectStrategy.DROP && scheduled.originEpoch != epoch) {
            return PolicyDropReason.STALE_EPOCH
        }
        if (policy is EffectPolicy.Latest &&
            scheduled.latestGeneration != null &&
            latestGenerationByKey[policy.key] != scheduled.latestGeneration
        ) {
            return PolicyDropReason.SUPERSEDED_BY_LATEST
        }
        return null
    }

    private fun releaseKeyBeforeFeedback(token: Long, policy: EffectPolicy) {
        if (policy is EffectPolicy.Queue) return
        val key = policy.key ?: return
        if (runningTokenByKey[key] == token) runningTokenByKey.remove(key)
    }

    private fun cancelManagedTask(token: Long) {
        jobsByToken.remove(token)?.cancel()
        when (val kind = kindsByToken[token]) {
            is TaskKind.RunEffect -> kind.key?.let { if (runningTokenByKey[it] == token) runningTokenByKey.remove(it) }
            is TaskKind.DebounceTimer -> if (debounceTokenByKey[kind.key] == token) debounceTokenByKey.remove(kind.key)
            null -> Unit
        }
        kindsByToken.remove(token)
    }

    private fun completeTask(token: Long) {
        jobsByToken.remove(token)
        val kind = kindsByToken.remove(token) ?: return

        when (kind) {
            is TaskKind.RunEffect -> {
                kind.key?.let { if (runningTokenByKey[it] == token) runningTokenByKey.remove(it) }
                if (kind.policy is EffectPolicy.Queue) startNextQueued(kind.policy.key)
            }
            is TaskKind.DebounceTimer -> if (debounceTokenByKey[kind.key] == token) debounceTokenByKey.remove(kind.key)
        }

        resumeIdleWaitersIfNeeded()
    }
}
