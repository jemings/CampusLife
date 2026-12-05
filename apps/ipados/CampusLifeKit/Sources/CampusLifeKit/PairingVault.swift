import Foundation
import Wire

/// One secret item the vault keeps its record in: the Keychain in the app (KeychainItem), memory in a test.
public protocol SecretStore: Sendable {
    /// The item's bytes, nil when there is none. Throws when it cannot be read.
    func read() throws -> Data?
    /// Puts data in place of the item. A write that fails leaves the item there was.
    func write(_ data: Data) throws
    /// Deletes the item, if there is one, so that the next write makes a new one.
    func remove() throws
}

/// A failure of the secret store itself, as a Keychain status other than success; not one of the data given to it.
public struct SecretStoreFailure: Error, Sendable, Hashable {
    public let operation: String
    public let status: Int32

    public init(operation: String, status: Int32) {
        self.operation = operation
        self.status = status
    }
}

/// The link this device keeps with its Hub, in one secret item (decision 13), as Android's link/PairingVault.kt. An
/// item that cannot be read or is not a record reads as no link: the device pairs again.
public final class PairingVault: @unchecked Sendable {
    /// pendingToken is the last token POST /v1/devices/me/token gave; token is kept until a request with it goes
    /// through, which ends token on the Hub (D23).
    public struct Record: Sendable, Hashable, CustomStringConvertible {
        public var hubURL: URL
        public var hubID: String
        public var deviceID: String
        public var token: String
        public var pendingToken: String?

        public init(hubURL: URL, hubID: String, deviceID: String, token: String, pendingToken: String? = nil) {
            self.hubURL = hubURL
            self.hubID = hubID
            self.deviceID = deviceID
            self.token = token
            self.pendingToken = pendingToken
        }

        /// The token every request carries: the last one the Hub gave.
        public var latest: String { pendingToken ?? token }

        public var description: String { "Record(hubURL: \(hubURL), hubID: \(hubID), deviceID: \(deviceID))" }
    }

    private let store: any SecretStore
    private let lock = NSRecursiveLock()

    public init(store: any SecretStore) {
        self.store = store
    }

    /// Nil when there is no link, and when the item cannot be read or is not a record this class wrote.
    public func read() -> Record? {
        lock.lock()
        defer { lock.unlock() }
        guard let data = try? store.read() else { return nil }
        return try? JSONDecoder().decode(Stored.self, from: data).record()
    }

    /// Replaces the item whole. A store that fails throws, and the record there was stays.
    public func write(_ record: Record) throws {
        lock.lock()
        defer { lock.unlock() }
        try store.write(try Self.encoded(record))
    }

    /// The record of a new pairing, replacing whatever record there was. A store that fails is given a new item once
    /// (#3 PR8 decision Q2, where Android renews its key): the Hub has paired a Device already, and this record is all
    /// that can reach it. The record there was is gone once the item is removed; if the new item fails too, this
    /// throws and there is no record left.
    public func replace(_ record: Record) throws {
        lock.lock()
        defer { lock.unlock() }
        let data = try Self.encoded(record)
        do {
            try store.write(data)
        } catch is SecretStoreFailure {
            try store.remove()
            try store.write(data)
        }
    }

    /// POST /v1/devices/me/token, sent with used, answered token. The request went through, so used is the token now,
    /// and token the one to use; one given before and never used no longer works.
    public func reissued(used: String, token: String) throws {
        lock.lock()
        defer { lock.unlock() }
        guard var record = read(), used == record.token || used == record.pendingToken else { return }
        record.token = used
        record.pendingToken = token
        try write(record)
    }

    /// A request with token went through: if it was the pending token, it is the token and the one before goes.
    public func worked(_ token: String) throws {
        lock.lock()
        defer { lock.unlock() }
        guard var record = read(), token == record.pendingToken else { return }
        record.token = token
        record.pendingToken = nil
        try write(record)
    }

    private static func encoded(_ record: Record) throws -> Data {
        let stored = Stored(
            hubURL: record.hubURL.absoluteString, hubID: record.hubID, deviceID: record.deviceID, token: record.token,
            pendingToken: record.pendingToken
        )
        return try JSONEncoder().encode(stored)
    }

    private struct Stored: Codable {
        var hubURL: String
        var hubID: String
        var deviceID: String
        var token: String
        var pendingToken: String?

        enum CodingKeys: String, CodingKey {
            case token
            case hubURL = "hub_url"
            case hubID = "hub_id"
            case deviceID = "device_id"
            case pendingToken = "pending_token"
        }

        func record() throws -> Record {
            guard let url = URL(string: hubURL) else { throw WireFormatError("hub_url \(hubURL)") }
            return Record(hubURL: url, hubID: hubID, deviceID: deviceID, token: token, pendingToken: pendingToken)
        }
    }
}
