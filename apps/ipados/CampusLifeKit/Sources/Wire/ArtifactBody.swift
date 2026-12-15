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
        throw WireFormatError("not read yet")
    }
}
