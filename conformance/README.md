# Shared conformance scenarios

Each `.scenario` file is run by both the Swift tests (`Tests/SpecKitTests/ConformanceScenarioTests.swift`)
and the Kotlin tests (`kotlin/src/test/.../ConformanceScenarioTest.kt`) against the same test feature.
A change to the runtime's rules updates the scenarios, and both languages must pass them.

## The test feature

State: `counter` and `log` (labels of applied feedback, in order).
Effects, named `<kind>:<value>`; each waits at a gate until the scenario opens it, then applies its label:

| kind | policy | stale strategy |
|---|---|---|
| concurrent | concurrent | accept |
| latest | latest("latest") | accept |
| queued | queue("queue") | accept |
| dropIfRunning | dropIfRunning("drop") | accept |
| restartable | restartable("restart") | accept |
| debounced | debounce("debounce", 0.3 s) | accept |
| staleDrop | concurrent | drop |
| staleAccept | concurrent | accept |
| failing | concurrent | accept; throws at once (no gate); the error maps to `failed:<value>` in the log |

A gate ignores cancellation, so a cancelled effect still returns feedback and the runtime must discard it.

## Commands (one per line; `#` starts a comment)

| command | meaning |
|---|---|
| `scenario: <title>` | title |
| `send start <kind> <value>` | sends the intent that schedules that effect |
| `send increment` | sends an intent with no effect (moves the epoch) |
| `started <label>` | waits until that effect has reached its gate |
| `open <label>` | opens that effect's gate |
| `sleepers <n>` | waits until the manual clock has at least n sleepers |
| `advance <seconds>` | advances the manual clock |
| `idle` | waits until the runtime is idle |
| `expect log <labels…>` | state.log equals the list (waits up to 2 s) |
| `expect starts <labels…>` | labels that reached a gate, in order |
| `expect journal <tokens…>` | effect events of the journal, in order: `scheduled(l)`, `started(l)`, `completed(l)`, `cancelled(l)`, `failed(l)`, `dropped(l,reason)` with reason `alreadyRunning`, `staleEpoch` or `supersededByLatest` |

Every waiting command gives up after 2 seconds and fails the scenario.
