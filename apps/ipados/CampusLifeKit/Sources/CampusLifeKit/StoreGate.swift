import Foundation

/// What holds the store's one connection between passes: the DeviceLink in the app. A write that must not wait while a
/// pass talks to the Hub, such as the copy of a file being captured, is made outside it.
public protocol StoreGate: Sendable {
    func betweenPasses<T>(_ body: () throws -> T) throws -> T
    /// Runs body when nothing holds the store now, and never waits; nil when something does.
    func ifBetweenPasses<T>(_ body: () throws -> T) throws -> T?
}

extension StoreGate {
    /// A gate that cannot tell runs nothing: what body would do waits for the next hold of the store.
    public func ifBetweenPasses<T>(_: () throws -> T) throws -> T? { nil }
}

extension DeviceLink: StoreGate {}

/// Work that needs no hold on the store, such as fetching an excerpt's body, or a store nothing else uses.
public struct Ungated: StoreGate {
    public init() {}

    public func betweenPasses<T>(_ body: () throws -> T) throws -> T {
        try body()
    }

    public func ifBetweenPasses<T>(_ body: () throws -> T) throws -> T? {
        try body()
    }
}
