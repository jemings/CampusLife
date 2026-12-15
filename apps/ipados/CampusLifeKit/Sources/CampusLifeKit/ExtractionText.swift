import Foundation
import Wire

/// The text of an extraction body (artifact/extraction), block by block, read by #76 PR3's rule (as Android's
/// Excerpts.read): at most readBytes of the body, bytes that are not UTF-8 are not text, and a block cut by the limit is
/// left out with what follows it. The body is read block by block, so the blocks before a cut still show.
public struct ExtractionText: Sendable, Hashable {
    /// A block with text, as the body orders them.
    public struct Block: Sendable, Hashable, Identifiable {
        public let id: String
        public let type: String
        public let text: String
        /// The doc_path Locators among the block's refs: the places of the original it came from (#16 PR8 decision 12).
        public let docPaths: [Locator]
    }

    public let blocks: [Block]
    /// Whether the body went on past readBytes, so blocks after these were not read.
    public let cut: Bool
    /// The greatest slide a block cites; nil when none does or the body was cut, as the rest could cite more.
    public let lastSlide: Int64?

    /// The bytes of an extraction body read at most, as Android's Excerpts.READ_BYTES.
    public static let readBytes = 1 << 20

    /// Reads at most readBytes of file; nil when they are not an extraction body's text.
    public static func read(_ file: URL) throws -> ExtractionText? {
        let handle = try FileHandle(forReadingFrom: file)
        defer { try? handle.close() }
        var head = Data()
        while head.count <= readBytes, let chunk = try handle.read(upToCount: readBytes + 1 - head.count), !chunk.isEmpty {
            head.append(chunk)
        }
        let cut = head.count > readBytes
        return read(cut ? head.prefix(readBytes) : head, cut: cut)
    }

    /// The text of head, the first bytes of a body; cut says the body went on past them.
    public static func read(_ head: Data, cut: Bool) -> ExtractionText? {
        guard isUTF8(head, cut: cut) else { return nil }
        var scanner = Scanner(Array(head))
        guard let found = scanner.blocks() else { return nil }
        var blocks: [Block] = []
        var lastSlide: Int64?
        for (index, slice) in found.slices.enumerated() {
            guard let block = try? JSONDecoder().decode(WireBlock.self, from: Data(slice)) else { break }
            var docPaths: [Locator] = []
            for case .object(let ref) in block.refs ?? [] {
                if case .string("slide")? = ref["kind"], case .integer(let slide)? = ref["slide"] {
                    lastSlide = max(lastSlide ?? slide, slide)
                }
                if case .string("no_doc_path")? = ref["kind"], let path = try? Locator.read(ref) {
                    docPaths.append(path)
                }
            }
            if let text = block.text {
                blocks.append(Block(id: block.id ?? String(index), type: block.blockType ?? "paragraph", text: text, docPaths: docPaths))
            }
        }
        let whole = !cut && found.ended
        return ExtractionText(blocks: blocks, cut: !whole, lastSlide: whole ? lastSlide : nil)
    }

    /// Whether head is UTF-8; when cut, a character the limit cut in two is the end of what was read.
    private static func isUTF8(_ head: Data, cut: Bool) -> Bool {
        if String(data: head, encoding: .utf8) != nil { return true }
        guard cut else { return false }
        return (1...3).contains { String(data: head.dropLast($0), encoding: .utf8) != nil }
    }

    private struct WireBlock: Decodable {
        let id: String?
        let blockType: String?
        let text: String?
        let refs: [JSONValue]?

        enum CodingKeys: String, CodingKey {
            case id, text, refs
            case blockType = "block_type"
        }
    }

    /// Finds the members of the top-level object's "blocks" array without reading them, so a body cut anywhere still
    /// gives the blocks before the cut.
    private struct Scanner {
        let bytes: [UInt8]
        var at = 0

        init(_ bytes: [UInt8]) {
            self.bytes = bytes
        }

        struct Found {
            var slices: [ArraySlice<UInt8>] = []
            /// Whether the array closed before the bytes ran out.
            var ended = false
        }

        static let blocksKey = Array("\"blocks\"".utf8)
        static let space: [UInt8] = [0x20, 0x09, 0x0A, 0x0D]
        static let valueEnd: [UInt8] = [UInt8(ascii: ","), UInt8(ascii: "}"), UInt8(ascii: "]")] + space

        /// The blocks' bytes; nil when the bytes are no object with a blocks array before they run out.
        mutating func blocks() -> Found? {
            skipSpace()
            guard take(UInt8(ascii: "{")) else { return nil }
            while true {
                skipSpace()
                guard let key = string() else { return nil }
                skipSpace()
                guard take(UInt8(ascii: ":")) else { return nil }
                skipSpace()
                if Array(bytes[key]) == Self.blocksKey {
                    return members()
                }
                guard value() else { return nil }
                skipSpace()
                guard take(UInt8(ascii: ",")) else { return nil }
            }
        }

        private mutating func members() -> Found? {
            guard take(UInt8(ascii: "[")) else { return nil }
            var found = Found()
            skipSpace()
            if take(UInt8(ascii: "]")) {
                found.ended = true
                return found
            }
            while true {
                skipSpace()
                let start = at
                guard value() else { return found }
                found.slices.append(bytes[start..<at])
                skipSpace()
                if take(UInt8(ascii: "]")) {
                    found.ended = true
                    return found
                }
                guard take(UInt8(ascii: ",")) else { return found }
            }
        }

        private mutating func skipSpace() {
            while at < bytes.count, Self.space.contains(bytes[at]) {
                at += 1
            }
        }

        private mutating func take(_ byte: UInt8) -> Bool {
            guard at < bytes.count, bytes[at] == byte else { return false }
            at += 1
            return true
        }

        /// A string's bytes, its quotes with them; nil when it does not close before the bytes run out.
        private mutating func string() -> Range<Int>? {
            let start = at
            guard take(UInt8(ascii: "\"")) else { return nil }
            while at < bytes.count {
                switch bytes[at] {
                case UInt8(ascii: "\\"):
                    at += 2
                case UInt8(ascii: "\""):
                    at += 1
                    return start..<at
                default:
                    at += 1
                }
            }
            return nil
        }

        /// Steps over one value; false when it does not end before the bytes run out.
        private mutating func value() -> Bool {
            guard at < bytes.count else { return false }
            switch bytes[at] {
            case UInt8(ascii: "\""):
                return string() != nil
            case UInt8(ascii: "{"), UInt8(ascii: "["):
                var depth = 0
                while at < bytes.count {
                    switch bytes[at] {
                    case UInt8(ascii: "\""):
                        guard string() != nil else { return false }
                        continue
                    case UInt8(ascii: "{"), UInt8(ascii: "["):
                        depth += 1
                    case UInt8(ascii: "}"), UInt8(ascii: "]"):
                        depth -= 1
                    default:
                        break
                    }
                    at += 1
                    if depth == 0 { return true }
                }
                return false
            default:
                while at < bytes.count, !Self.valueEnd.contains(bytes[at]) {
                    at += 1
                }
                return at < bytes.count
            }
        }
    }
}
