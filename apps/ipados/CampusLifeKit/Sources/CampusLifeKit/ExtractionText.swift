import Foundation

/// The text of an extraction body (artifact/extraction), block by block.
public struct ExtractionText: Sendable, Hashable {
    public struct Block: Sendable, Hashable, Identifiable {
        public let id: String
        public let type: String
        public let text: String
    }

    public let blocks: [Block]
    public let cut: Bool
    public let lastSlide: Int64?

    /// The bytes of an extraction body read at most, as Android's Excerpts.READ_BYTES.
    public static let readBytes = 1 << 20

    public static func read(_ file: URL) throws -> ExtractionText? {
        throw Unimplemented()
    }

    public static func read(_ head: Data, cut: Bool) -> ExtractionText? {
        nil
    }
}
