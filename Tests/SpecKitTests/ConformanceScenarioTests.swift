import Foundation
import Testing
import SpecKit
import SpecKitTesting

// Runs every conformance/*.scenario file (shared with the Kotlin tests) against ScenarioFeature.
// Format and feature: conformance/README.md.

private let conformanceDirectory = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent() // SpecKitTests
    .deletingLastPathComponent() // Tests
    .deletingLastPathComponent() // repository root
    .appendingPathComponent("conformance")

private func scenarioFiles() -> [String] {
    let names = (try? FileManager.default.contentsOfDirectory(atPath: conformanceDirectory.path)) ?? []
    return names.filter { $0.hasSuffix(".scenario") }.sorted()
}

@Suite("Shared conformance scenarios", .serialized)
struct ConformanceScenarioTests {
    @Test("the scenario folder is found and not empty")
    func scenariosExist() {
        #expect(scenarioFiles().count >= 9)
    }

    @Test("scenario", arguments: scenarioFiles())
    func scenario(_ file: String) async throws {
        let text = try String(contentsOf: conformanceDirectory.appendingPathComponent(file), encoding: .utf8)
        let clock = ManualRuntimeClock()
        let gates = ScenarioGates()
        let runtime = FeatureRuntime<ScenarioFeature>(
            dependencies: .init(gates: gates),
            configuration: .init(clock: clock.clock),
            effectExecutor: ScenarioFeature.execute
        )

        for (index, raw) in text.split(separator: "\n", omittingEmptySubsequences: false).enumerated() {
            let line = raw.trimmingCharacters(in: .whitespaces)
            if line.isEmpty || line.hasPrefix("#") || line.hasPrefix("scenario:") { continue }
            let parts = line.split(separator: " ").map(String.init)
            let at = "\(file):\(index + 1) `\(line)`"

            switch parts[0] {
            case "send":
                if parts[1] == "increment" {
                    await runtime.send(.increment)
                } else {
                    let effect = try #require(ScenarioFeature.Effect(kind: parts[2], value: parts[3]), "\(at): unknown kind")
                    await runtime.send(.start(effect))
                }
            case "started":
                let label = parts[1]
                let ok = await eventually { await gates.starts().contains(label) }
                let starts = await gates.starts()
                try #require(ok, "\(at): \(label) never started; starts: \(starts)")
            case "open":
                await gates.open(parts[1])
            case "sleepers":
                let count = Int(parts[1]) ?? 1
                let ok = await eventually { clock.pendingSleeperCount >= count }
                try #require(ok, "\(at): only \(clock.pendingSleeperCount) sleepers")
            case "advance":
                clock.advance(by: TimeInterval(parts[1]) ?? 0)
            case "idle":
                let ok = await withinTimeout { await runtime.waitUntilIdle() }
                try #require(ok, "\(at): runtime never became idle")
            case "expect":
                let expected = Array(parts.dropFirst(2))
                switch parts[1] {
                case "log":
                    let ok = await eventually { await runtime.currentState().log == expected }
                    let log = await runtime.currentState().log
                    try #require(ok, "\(at): log is \(log)")
                case "starts":
                    let ok = await eventually { await gates.starts() == expected }
                    let starts = await gates.starts()
                    try #require(ok, "\(at): starts are \(starts)")
                case "journal":
                    let ok = await eventually { journalTokens(await runtime.journalSnapshot()) == expected }
                    let journal = journalTokens(await runtime.journalSnapshot())
                    try #require(ok, "\(at): journal is \(journal)")
                default:
                    Issue.record("\(at): unknown expectation")
                }
            default:
                Issue.record("\(at): unknown command")
            }
        }

        await runtime.shutdown()
    }
}

private func journalTokens(_ entries: [RuntimeJournalEntry<ScenarioFeature.Intent, ScenarioFeature.Effect>]) -> [String] {
    entries.compactMap { entry in
        switch entry.event {
        case .effectScheduled(let effect, _, _): return "scheduled(\(effect.label))"
        case .effectStarted(let effect, _): return "started(\(effect.label))"
        case .effectCompleted(let effect, _): return "completed(\(effect.label))"
        case .effectCancelled(let effect): return "cancelled(\(effect.label))"
        case .effectFailed(let effect, _): return "failed(\(effect.label))"
        case .effectDropped(let effect, let reason): return "dropped(\(effect.label),\(reason.rawValue))"
        default: return nil
        }
    }
}

/// Polls a condition (yield + 1 ms back-off) for up to 2 s.
private func eventually(_ condition: @escaping () async -> Bool) async -> Bool {
    for _ in 0..<2000 {
        if await condition() { return true }
        await Task.yield()
        try? await Task.sleep(nanoseconds: 1_000_000)
    }
    return await condition()
}

/// Runs `operation`; false when it has not finished within 2 s.
private func withinTimeout(_ operation: @escaping @Sendable () async -> Void) async -> Bool {
    await withTaskGroup(of: Bool.self) { group in
        group.addTask { await operation(); return true }
        group.addTask { try? await Task.sleep(nanoseconds: 2_000_000_000); return false }
        let first = await group.next() ?? false
        group.cancelAll()
        return first
    }
}

/// Records effect starts and holds each effect until its gate opens. Ignores cancellation on purpose.
private actor ScenarioGates {
    private var started: [String] = []
    private var opened: Set<String> = []
    private var blocked: [String: [CheckedContinuation<Void, Never>]] = [:]

    func pass(_ label: String) async {
        started.append(label)
        guard !opened.contains(label) else { return }
        await withCheckedContinuation { continuation in
            blocked[label, default: []].append(continuation)
        }
    }

    func open(_ label: String) {
        opened.insert(label)
        blocked.removeValue(forKey: label)?.forEach { $0.resume() }
    }

    func starts() -> [String] { started }
}

private enum ScenarioError: Error { case expected }

private struct ScenarioFeature: FeatureSpec {
    struct State: Equatable, Sendable {
        var counter = 0
        var log: [String] = []
    }

    enum Intent: Sendable {
        case increment
        case start(Effect)
        case applied(String)
        case failed(String)
    }

    enum Effect: Hashable, Sendable {
        case concurrent(String), latest(String), queued(String), dropIfRunning(String), restartable(String)
        case debounced(String), staleDrop(String), staleAccept(String), failing(String)

        init?(kind: String, value: String) {
            switch kind {
            case "concurrent": self = .concurrent(value)
            case "latest": self = .latest(value)
            case "queued": self = .queued(value)
            case "dropIfRunning": self = .dropIfRunning(value)
            case "restartable": self = .restartable(value)
            case "debounced": self = .debounced(value)
            case "staleDrop": self = .staleDrop(value)
            case "staleAccept": self = .staleAccept(value)
            case "failing": self = .failing(value)
            default: return nil
            }
        }

        var label: String {
            switch self {
            case .concurrent(let v): return "concurrent:\(v)"
            case .latest(let v): return "latest:\(v)"
            case .queued(let v): return "queued:\(v)"
            case .dropIfRunning(let v): return "dropIfRunning:\(v)"
            case .restartable(let v): return "restartable:\(v)"
            case .debounced(let v): return "debounced:\(v)"
            case .staleDrop(let v): return "staleDrop:\(v)"
            case .staleAccept(let v): return "staleAccept:\(v)"
            case .failing(let v): return "failing:\(v)"
            }
        }
    }

    typealias Output = String

    struct Dependencies: Sendable {
        let gates: ScenarioGates
    }

    static var initialState: State { .init() }

    static let execute: FeatureEffectExecutor<ScenarioFeature> = { effect, dependencies in
        if case .failing = effect { throw ScenarioError.expected }
        await dependencies.gates.pass(effect.label)
        return .init(intents: [.applied(effect.label)])
    }

    static func reduce(state: inout State, intent: Intent) -> ReduceResult<Effect, Output> {
        switch intent {
        case .increment:
            state.counter += 1
            return .none
        case .start(let effect):
            return .init(effects: [effect])
        case .applied(let label):
            state.log.append(label)
            return .none
        case .failed(let value):
            state.log.append("failed:\(value)")
            return .none
        }
    }

    static func policy(for effect: Effect) -> EffectPolicy {
        switch effect {
        case .concurrent, .staleDrop, .staleAccept, .failing: return .concurrent
        case .latest: return .latest("latest")
        case .queued: return .queue("queue")
        case .dropIfRunning: return .dropIfRunning("drop")
        case .restartable: return .restartable("restart")
        case .debounced: return .debounce("debounce", 0.3)
        }
    }

    static func staleStrategy(for effect: Effect) -> StaleEffectStrategy {
        if case .staleDrop = effect { return .drop }
        return .accept
    }

    static func mapEffectError(_ error: any Error, effect: Effect) -> Intent? {
        if case .failing(let value) = effect { return .failed(value) }
        return nil
    }
}
