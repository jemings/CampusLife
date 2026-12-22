import Foundation

/// Work on the store done one piece at a time in the order it was asked for, off the caller's thread, each piece holding
/// gate (#176 decision 4). A lock promises no order among those that wait for it, and a pass may hold the store for as long
/// as the Hub takes: here only the first piece waits for it, and the next asks once that one has ended.
public final class OrderedStoreWork: @unchecked Sendable {
    private let gate: any StoreGate
    private let queue = DispatchQueue(label: "campuslife.ordered-store-work", qos: .userInitiated, attributes: .concurrent)

    public init(gate: any StoreGate) {
        self.gate = gate
    }

    /// Runs work after all asked for before it, then done with its result before the next begins.
    public func perform<T>(_ work: @escaping @Sendable () throws -> T, then done: @escaping @Sendable (Result<T, any Error>) -> Void) {
        let gate = gate
        queue.async { done(Result { try gate.betweenPasses(work) }) }
    }

    /// Returns once all asked for so far has ended.
    func idle() {
        queue.sync(flags: .barrier) {}
    }
}
