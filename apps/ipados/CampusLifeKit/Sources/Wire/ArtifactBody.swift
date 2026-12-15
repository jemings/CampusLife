import Foundation

/// artifact/body, the envelope a lecture_note and a transcript body share (D13, #16 PR8d decision 2): the whole body
/// read at once, its blocks with their Locators and its warnings, which the Hub writes after the blocks as it sorts the
/// keys (canonical_json). The open values (block type, warning code, Locator kind) come as their names; members this
/// build does not know are left behind. A body past maxBytes is not read: one cut short would lose its warnings.
public struct ArtifactBody: Sendable, Hashable {
    public static let maxBytes = 1 << 20

    public struct Block: Sendable, Hashable, Identifiable {
        public let id: String
        /// The block_type as the Hub named it, known or not.
        public let type: String
        public let text: String?
        public let payload: [String: JSONValue]?
        /// Where the block rests; empty for a block with no evidence.
        public let refs: [Locator]

        public init(id: String, type: String, text: String?, payload: [String: JSONValue]?, refs: [Locator]) {
            self.id = id
            self.type = type
            self.text = text
            self.payload = payload
            self.refs = refs
        }
    }

    public struct Warning: Sendable, Hashable {
        /// The code as the Hub named it, known or not.
        public let code: String
        /// The count its payload gives, when it gives an integer one.
        public let count: Int64?

        public init(code: String, count: Int64?) {
            self.code = code
            self.count = count
        }
    }

    public let blocks: [Block]
    public let warnings: [Warning]

    public init(blocks: [Block], warnings: [Warning]) {
        self.blocks = blocks
        self.warnings = warnings
    }

    /// The body data holds; it throws for one past maxBytes or one that is not an artifact/body.
    public static func read(_ data: Data) throws -> ArtifactBody {
        guard data.count <= maxBytes else {
            throw WireFormatError("an Artifact body of \(data.count) bytes, past \(maxBytes)")
        }
        let json = try WireJSON.decode([String: JSONValue].self, from: data)
        guard case .array(let blocks)? = json["blocks"] else { throw WireFormatError("an Artifact body without blocks") }
        var warnings: [Warning] = []
        switch json["warnings"] {
        case nil:
            break
        case .array(let values)?:
            warnings = try values.map(warning)
        default:
            throw WireFormatError("an Artifact body whose warnings are not an array")
        }
        return ArtifactBody(blocks: try blocks.map(block), warnings: warnings)
    }

    private static func block(_ value: JSONValue) throws -> Block {
        guard case .object(let members) = value else { throw WireFormatError("a block that is not an object") }
        guard case .string(let id)? = members["id"] else { throw WireFormatError("a block without its id") }
        guard case .string(let type)? = members["block_type"] else { throw WireFormatError("a block without its block_type") }
        guard case .array(let refs)? = members["refs"] else { throw WireFormatError("a block without its refs") }
        var text: String?
        switch members["text"] {
        case nil: break
        case .string(let written)?: text = written
        default: throw WireFormatError("a block whose text is not a string")
        }
        var payload: [String: JSONValue]?
        switch members["payload"] {
        case nil: break
        case .object(let object)?: payload = object
        default: throw WireFormatError("a block whose payload is not an object")
        }
        let locators = try refs.map { ref -> Locator in
            guard case .object(let locator) = ref else { throw WireFormatError("a ref that is not an object") }
            return try Locator.read(locator)
        }
        return Block(id: id, type: type, text: text, payload: payload, refs: locators)
    }

    private static func warning(_ value: JSONValue) throws -> Warning {
        guard case .object(let members) = value, case .string(let code)? = members["code"] else {
            throw WireFormatError("a warning without its code")
        }
        var count: Int64?
        if case .object(let payload)? = members["payload"], case .integer(let number)? = payload["count"] {
            count = number
        }
        return Warning(code: code, count: count)
    }
}
