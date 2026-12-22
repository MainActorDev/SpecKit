# SpecKit

Reducer-style feature state machines for **Swift** and **Kotlin**, with one set of rules for both.

A feature is a `FeatureSpec`: a state, intents, a pure `reduce` that returns the next state plus effects
(as data) and one-off outputs, and an executor that runs effects. The runtime reduces one intent at a
time and runs each effect under a policy:

| Policy | Behaviour |
|---|---|
| `concurrent` | runs at once, alongside everything else |
| `latest(key)` | every submission runs; only the newest one's feedback is applied |
| `queue(key)` | one at a time per key, in order |
| `dropIfRunning(key)` | dropped while the key is running |
| `restartable(key)` | cancels the running one, then runs |
| `debounce(key, delay)` | runs after `delay` without a newer submission |

Feedback from an effect scheduled before a newer state commit is dropped by default (`staleStrategy`),
errors can map back to intents (`mapEffectError`), and a bounded journal records what happened.

## Swift (Swift Package Manager)

```swift
.package(url: "https://github.com/MainActorDev/SpecKit.git", from: "0.1.0")
```

Products: `SpecKit` (runtime, Foundation only), `SpecKitSwiftUI` (`FeatureObservableStore`),
`SpecKitTesting` (`ManualRuntimeClock`). iOS 14+, macOS 11+.

## Kotlin (`kotlin/`)

JVM library (works on Android), depends only on kotlinx-coroutines. `FeatureRuntime` exposes `state` as a
`StateFlow` (Compose: `collectAsStateWithLifecycle()`) and `outputs` as a `SharedFlow`; effects are children
of the scope you pass (for example `viewModelScope`). Differences from Swift, by design:

- `reduce(state, intent)` returns a `Reduction(nextState, effects, outputs)` instead of mutating `inout` state.
- Delays are `kotlin.time.Duration`.
- No `RuntimeScope`: the parent `CoroutineScope` does that job.
- `StateFlow` conflates equal consecutive states.

## One set of rules: `conformance/`

Each `conformance/*.scenario` file scripts intents, gate openings and clock ticks, and states the expected
state log, effect starts and journal. The Swift and Kotlin test suites both run every file; a rule change
updates the scenarios and both languages. See `conformance/README.md`.

```bash
swift test                      # Swift, incl. the scenarios
(cd kotlin && ./gradlew test)   # Kotlin, incl. the scenarios
```

## Origin

The Swift runtime is copied from [Construkt](https://github.com/MainActor-dev/Construkt) at `a0695b50`
(MIT, same owner); Construkt keeps its own copy and is unchanged. See `CHANGELOG.md`.
