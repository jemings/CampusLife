import Foundation

/// The contract version this client speaks, sent as CampusLife-Contract on every request (E18).
public let contractVersion: Int64 = 1

/// The JSON every wire model goes through. Members a newer Hub adds are skipped (E21), and an optional member
/// that is nil is not written.
public enum WireJSON {
    public static func decode<T: Decodable>(_ type: T.Type, from data: Data) throws -> T {
        try JSONDecoder().decode(type, from: data)
    }

    public static func encode<T: Encodable>(_ value: T) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return try encoder.encode(value)
    }
}

/// A value the contract does not allow, such as an instant without milliseconds.
public struct WireFormatError: Error, CustomStringConvertible, Sendable {
    public let description: String

    public init(_ description: String) {
        self.description = description
    }
}
