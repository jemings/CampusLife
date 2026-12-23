import Foundation
import Wire

func nfc(_ text: String) -> String {
    text.precomposedStringWithCanonicalMapping
}

/// A UUIDv4 in the lowercase form the contract's id pattern takes.
func newID() -> String {
    UUID().uuidString.lowercased()
}

/// The UUIDv4 the Hub's item_form.derived makes of the same: what is made again from one seed has the ids it had (D4).
func derivedID(_ seed: String, _ role: String, _ index: Int) -> String {
    var digest = SHA256()
    digest.update("\(seed)/\(role)/\(index)".utf8)
    var bytes = Array(digest.finalize().prefix(16))
    bytes[6] = bytes[6] & 0x0f | 0x40
    bytes[8] = bytes[8] & 0x3f | 0x80
    return NSUUID(uuidBytes: bytes).uuidString.lowercased()
}

func jsonText(_ value: some Encodable) throws -> String {
    String(decoding: try WireJSON.encode(value), as: UTF8.self)
}

func jsonValue<T: Decodable>(_ type: T.Type, from text: String) throws -> T {
    try WireJSON.decode(type, from: Data(text.utf8))
}

extension JSONValue {
    /// The same JSON with every string value in NFC; keys are left as they are. A number JSON cannot write is
    /// refused here, before anything is queued.
    func canonical() throws -> JSONValue {
        switch self {
        case .string(let text):
            return .string(nfc(text))
        case .number(let number):
            guard number.isFinite else { throw StoreError.refused("\(number) is not a JSON number") }
            return self
        case .array(let values):
            return .array(try values.map { try $0.canonical() })
        case .object(let members):
            return .object(try members.mapValues { try $0.canonical() })
        case .null, .bool, .integer:
            return self
        }
    }
}
