import Foundation

/// JSON the app passes along without reading it (#16 decision 5). An integer keeps all 64 bits, a number with a
/// fraction is a Double, and a member that is null stays apart from one that is absent.
public enum JSONValue: Sendable, Hashable {
    case null
    case bool(Bool)
    case integer(Int64)
    case number(Double)
    case string(String)
    case array([JSONValue])
    case object([String: JSONValue])
}

extension JSONValue: Codable {
    public init(from decoder: any Decoder) throws {
        let container = try decoder.singleValueContainer()
        if container.decodeNil() {
            self = .null
        } else if let value = try? container.decode(Bool.self) {
            self = .bool(value)
        } else if let value = try? container.decode(Int64.self) {
            self = .integer(value)
        } else if let value = try? container.decode(Double.self) {
            self = .number(value)
        } else if let value = try? container.decode(String.self) {
            self = .string(value)
        } else if let value = try? container.decode([JSONValue].self) {
            self = .array(value)
        } else {
            self = .object(try container.decode([String: JSONValue].self))
        }
    }

    public func encode(to encoder: any Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .null: try container.encodeNil()
        case .bool(let value): try container.encode(value)
        case .integer(let value): try container.encode(value)
        case .number(let value): try container.encode(value)
        case .string(let value): try container.encode(value)
        case .array(let value): try container.encode(value)
        case .object(let value): try container.encode(value)
        }
    }
}

extension JSONValue {
    /// The JSON a model writes.
    public init(encoding value: some Encodable) throws {
        self = try WireJSON.decode(JSONValue.self, from: WireJSON.encode(value))
    }

    /// This JSON read as a model.
    public func decoded<T: Decodable>(as type: T.Type) throws -> T {
        try WireJSON.decode(type, from: WireJSON.encode(self))
    }

    /// The members of an object, the JSON a model writes when it is one.
    public static func members(of value: some Encodable) throws -> [String: JSONValue] {
        guard case .object(let members) = try JSONValue(encoding: value) else {
            throw WireFormatError("\(type(of: value)) is not written as a JSON object")
        }
        return members
    }
}
