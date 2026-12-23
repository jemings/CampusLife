import Foundation

/// A screen's store work: run off the main thread between passes, as a pass may hold the store for as long as the Hub
/// takes, and its result handed back on the main actor.
public struct StoreWork: Sendable {
    private let gate: any StoreGate
    private let run: @Sendable (@escaping @Sendable () -> Void) -> Void
    private let back: @Sendable (@escaping @MainActor @Sendable () -> Void) -> Void

    public init(gate: any StoreGate, run: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void) {
        self.init(gate: gate, run: run, back: { done in
            if Thread.isMainThread { MainActor.assumeIsolated(done) } else { DispatchQueue.main.async { done() } }
        })
    }

    /// back: takes what is handed back to the main actor. A test on Linux says for itself that it is there, as no thread of
    /// its runner is the main one.
    init(
        gate: any StoreGate, run: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void,
        back: @escaping @Sendable (@escaping @MainActor @Sendable () -> Void) -> Void
    ) {
        self.gate = gate
        self.run = run
        self.back = back
    }

    public func perform<T: Sendable>(
        _ work: @escaping @Sendable () throws -> T, then done: @escaping @MainActor (Result<T, any Error>) -> Void
    ) {
        let gate = gate
        let back = back
        run {
            let result = Result<T, any Error> { try gate.betweenPasses(work) }
            back { done(result) }
        }
    }
}
