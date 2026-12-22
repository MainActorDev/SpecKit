package io.github.mainactordev.speckit

import io.github.mainactordev.speckit.testing.ManualRuntimeClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import kotlin.time.Duration.Companion.seconds

/** Runs every conformance/\*.scenario file (shared with the Swift tests). Format: conformance/README.md. */
@RunWith(Parameterized::class)
class ConformanceScenarioTest(private val file: String) {
    companion object {
        private val directory = File(
            System.getProperty("speckit.conformance") ?: error("speckit.conformance not set (see build.gradle.kts)"),
        )

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun files(): List<Array<Any>> {
            val names = directory.listFiles { f -> f.name.endsWith(".scenario") }?.map { it.name }?.sorted().orEmpty()
            check(names.size >= 9) { "expected at least 9 scenarios in $directory, found ${names.size}" }
            return names.map { arrayOf(it) }
        }
    }

    @Test
    fun scenario() = runBlocking {
        val clock = ManualRuntimeClock()
        val gates = ScenarioGates()
        val scope = CoroutineScope(SupervisorJob())
        val runtime = FeatureRuntime(
            spec = ScenarioFeature,
            dependencies = gates,
            parentScope = scope,
            configuration = RuntimeConfiguration(clock = clock.clock),
            executor = ScenarioFeature.execute,
        )

        File(directory, file).readLines().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("scenario:")) return@forEachIndexed
            val parts = line.split(" ")
            val at = "$file:${index + 1} `$line`"

            when (parts[0]) {
                "send" ->
                    if (parts[1] == "increment") {
                        runtime.send(ScenarioIntent.Increment)
                    } else {
                        val effect = ScenarioEffect.of(parts[2], parts[3]) ?: fail("$at: unknown kind") as Nothing
                        runtime.send(ScenarioIntent.Start(effect))
                    }
                "started" -> require(eventually { gates.starts().contains(parts[1]) }) {
                    "$at: ${parts[1]} never started; starts: ${gates.starts()}"
                }
                "open" -> gates.open(parts[1])
                "sleepers" -> {
                    val count = parts[1].toInt()
                    require(eventually { clock.pendingSleeperCount >= count }) {
                        "$at: only ${clock.pendingSleeperCount} sleepers"
                    }
                }
                "advance" -> clock.advance(parts[1].toDouble().seconds)
                "idle" -> require(withTimeoutOrNull(2.seconds) { runtime.waitUntilIdle() } != null) {
                    "$at: runtime never became idle"
                }
                "expect" -> {
                    val expected = parts.drop(2)
                    when (parts[1]) {
                        "log" -> require(eventually { runtime.currentState().log == expected }) {
                            "$at: log is ${runBlocking { runtime.currentState().log }}"
                        }
                        "starts" -> require(eventually { gates.starts() == expected }) {
                            "$at: starts are ${gates.starts()}"
                        }
                        "journal" -> require(eventually { journalTokens(runtime.journalSnapshot()) == expected }) {
                            "$at: journal is ${runBlocking { journalTokens(runtime.journalSnapshot()) }}"
                        }
                        else -> fail("$at: unknown expectation")
                    }
                }
                else -> fail("$at: unknown command")
            }
        }

        runtime.shutdown()
        scope.cancel()
        assertTrue(true)
    }
}

private fun journalTokens(entries: List<RuntimeJournalEntry<ScenarioIntent, ScenarioEffect>>): List<String> =
    entries.mapNotNull { entry ->
        when (val e = entry.event) {
            is RuntimeJournalEvent.EffectScheduled -> "scheduled(${e.effect.label})"
            is RuntimeJournalEvent.EffectStarted -> "started(${e.effect.label})"
            is RuntimeJournalEvent.EffectCompleted -> "completed(${e.effect.label})"
            is RuntimeJournalEvent.EffectCancelled -> "cancelled(${e.effect.label})"
            is RuntimeJournalEvent.EffectFailed -> "failed(${e.effect.label})"
            is RuntimeJournalEvent.EffectDropped -> "dropped(${e.effect.label},${e.reason.wireName})"
            else -> null
        }
    }

/** Polls [condition] every millisecond for up to 2 s. */
private suspend fun eventually(condition: suspend () -> Boolean): Boolean {
    repeat(2000) {
        if (condition()) return true
        delay(1)
    }
    return condition()
}

/** Records effect starts and holds each effect until its gate opens. Ignores cancellation on purpose. */
internal class ScenarioGates {
    private val lock = Any()
    private val started = ArrayList<String>()
    private val opened = HashSet<String>()
    private val blocked = HashMap<String, MutableList<CompletableDeferred<Unit>>>()

    suspend fun pass(label: String) {
        val gate = synchronized(lock) {
            started.add(label)
            if (label in opened) null else CompletableDeferred<Unit>().also { blocked.getOrPut(label) { mutableListOf() }.add(it) }
        } ?: return
        withContext(NonCancellable) { gate.await() }
    }

    fun open(label: String) {
        val waiting = synchronized(lock) {
            opened.add(label)
            blocked.remove(label).orEmpty()
        }
        waiting.forEach { it.complete(Unit) }
    }

    fun starts(): List<String> = synchronized(lock) { started.toList() }
}

internal data class ScenarioState(val counter: Int = 0, val log: List<String> = emptyList())

internal sealed interface ScenarioIntent {
    data object Increment : ScenarioIntent
    data class Start(val effect: ScenarioEffect) : ScenarioIntent
    data class Applied(val label: String) : ScenarioIntent
    data class Failed(val value: String) : ScenarioIntent
}

internal data class ScenarioEffect(val kind: String, val value: String) {
    val label: String get() = "$kind:$value"

    companion object {
        private val kinds = setOf(
            "concurrent", "latest", "queued", "dropIfRunning", "restartable",
            "debounced", "staleDrop", "staleAccept", "failing",
        )

        fun of(kind: String, value: String): ScenarioEffect? = if (kind in kinds) ScenarioEffect(kind, value) else null
    }
}

private class ExpectedFailure : Exception("expected")

internal object ScenarioFeature : FeatureSpec<ScenarioState, ScenarioIntent, ScenarioEffect, String, ScenarioGates> {
    override val initialState = ScenarioState()

    val execute: FeatureEffectExecutor<ScenarioIntent, ScenarioEffect, String, ScenarioGates> = { effect, gates ->
        if (effect.kind == "failing") throw ExpectedFailure()
        gates.pass(effect.label)
        EffectFeedback(intents = listOf(ScenarioIntent.Applied(effect.label)))
    }

    override fun reduce(state: ScenarioState, intent: ScenarioIntent): Reduction<ScenarioState, ScenarioEffect, String> =
        when (intent) {
            ScenarioIntent.Increment -> Reduction(state.copy(counter = state.counter + 1))
            is ScenarioIntent.Start -> Reduction(state, effects = listOf(intent.effect))
            is ScenarioIntent.Applied -> Reduction(state.copy(log = state.log + intent.label))
            is ScenarioIntent.Failed -> Reduction(state.copy(log = state.log + "failed:${intent.value}"))
        }

    override fun policy(effect: ScenarioEffect): EffectPolicy = when (effect.kind) {
        "latest" -> EffectPolicy.Latest(EffectKey("latest"))
        "queued" -> EffectPolicy.Queue(EffectKey("queue"))
        "dropIfRunning" -> EffectPolicy.DropIfRunning(EffectKey("drop"))
        "restartable" -> EffectPolicy.Restartable(EffectKey("restart"))
        "debounced" -> EffectPolicy.Debounce(EffectKey("debounce"), 0.3.seconds)
        else -> EffectPolicy.Concurrent
    }

    override fun staleStrategy(effect: ScenarioEffect): StaleEffectStrategy =
        if (effect.kind == "staleDrop") StaleEffectStrategy.DROP else StaleEffectStrategy.ACCEPT

    override fun mapEffectError(error: Throwable, effect: ScenarioEffect): ScenarioIntent? =
        if (effect.kind == "failing") ScenarioIntent.Failed(effect.value) else null
}
