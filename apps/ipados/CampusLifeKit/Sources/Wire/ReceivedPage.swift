import Foundation

/// A changes page as the Hub sent it: the page decoded, and the data of each change as the text it came in, which
/// entity_cache keeps (client.sql). Encoding the decoded data again would reorder its members and rewrite numbers.
public struct ReceivedPage: Sendable, Hashable {
    public let page: ChangesPage
    /// The data of each change in page order, nil for a change without data.
    public let rowTexts: [String?]

    public init(_ body: Data) throws {
        let page = try WireJSON.decode(ChangesPage.self, from: body)
        let texts = try page.changes.map { change in
            try change.data.map { String(decoding: try WireJSON.encode($0), as: UTF8.self) }
        }
        _ = RawJSON.changeData
        guard texts.count == page.changes.count else {
            throw WireFormatError("the page holds \(page.changes.count) changes but \(texts.count) were found in its text")
        }
        for (change, text) in zip(page.changes, texts) where (change.data == nil) != (text == nil) {
            throw WireFormatError("the data of change \(change.entity.rawValue) \(change.id) was not found in the page text")
        }
        self.page = page
        rowTexts = texts
    }
}

/// Finds where values lie in a JSON text without decoding them. It reads only what the decoder already took, so it
/// checks the structure and leaves the values to the decoder.
private enum RawJSON {
    static func changeData(in bytes: [UInt8]) throws -> [String?] {
        var scanner = Scanner(bytes: bytes)
        var found: [String?]?
        try scanner.object { key, scanner in
            guard key == "changes" else {
                _ = try scanner.value()
                return
            }
            guard found == nil else { throw WireFormatError("a page with two changes members") }
            var texts: [String?] = []
            try scanner.array { scanner in
                var data: String?
                var seen = false
                try scanner.object { key, scanner in
                    let span = try scanner.value()
                    guard key == "data" else { return }
                    guard !seen else { throw WireFormatError("a change with two data members") }
                    seen = true
                    let text = String(decoding: bytes[span], as: UTF8.self)
                    data = text == "null" ? nil : text
                }
                texts.append(data)
            }
            found = texts
        }
        try scanner.end()
        guard let found else { throw WireFormatError("a page without changes") }
        return found
    }

    struct Scanner {
        let bytes: [UInt8]
        var at = 0

        static let quote = UInt8(ascii: "\"")
        static let backslash = UInt8(ascii: "\\")
        static let space: [UInt8] = [0x20, 0x09, 0x0A, 0x0D]
        static let valueEnds: [UInt8] = Array(",]} \t\n\r".utf8)

        /// Skips one value and returns where it lies.
        mutating func value() throws -> Range<Int> {
            guard let first = peek() else { throw WireFormatError("the text ends before a value") }
            let start = at
            switch first {
            case Self.quote:
                try skipString()
            case UInt8(ascii: "{"):
                try object { _, scanner in _ = try scanner.value() }
            case UInt8(ascii: "["):
                try array { scanner in _ = try scanner.value() }
            default:
                while at < bytes.count, !Self.valueEnds.contains(bytes[at]) {
                    at += 1
                }
            }
            guard at > start else { throw WireFormatError("no value at byte \(start)") }
            return start..<at
        }

        mutating func object(_ member: (String, inout Scanner) throws -> Void) throws {
            try take(UInt8(ascii: "{"))
            if peek() == UInt8(ascii: "}") {
                at += 1
                return
            }
            while true {
                let key = try string()
                try take(UInt8(ascii: ":"))
                try member(key, &self)
                if peek() == UInt8(ascii: ",") {
                    at += 1
                } else {
                    return try take(UInt8(ascii: "}"))
                }
            }
        }

        mutating func array(_ element: (inout Scanner) throws -> Void) throws {
            try take(UInt8(ascii: "["))
            if peek() == UInt8(ascii: "]") {
                at += 1
                return
            }
            while true {
                try element(&self)
                if peek() == UInt8(ascii: ",") {
                    at += 1
                } else {
                    return try take(UInt8(ascii: "]"))
                }
            }
        }

        mutating func end() throws {
            guard peek() == nil else { throw WireFormatError("more after the value at byte \(at)") }
        }

        /// A member name; one written with escapes is read as the decoder reads it.
        private mutating func string() throws -> String {
            guard peek() == Self.quote else { throw WireFormatError("no member name at byte \(at)") }
            let start = at
            try skipString()
            let quoted = bytes[start..<at]
            if quoted.contains(Self.backslash) {
                return try WireJSON.decode([String].self, from: Data([UInt8(ascii: "[")] + quoted + [UInt8(ascii: "]")]))[0]
            }
            return String(decoding: quoted.dropFirst().dropLast(), as: UTF8.self)
        }

        private mutating func skipString() throws {
            at += 1
            while at < bytes.count {
                switch bytes[at] {
                case Self.backslash:
                    at += 2
                case Self.quote:
                    at += 1
                    return
                default:
                    at += 1
                }
            }
            throw WireFormatError("a string runs to the end of the text")
        }

        private mutating func take(_ byte: UInt8) throws {
            guard peek() == byte else { throw WireFormatError("expected \(Character(UnicodeScalar(byte))) at byte \(at)") }
            at += 1
        }

        private mutating func peek() -> UInt8? {
            while at < bytes.count, Self.space.contains(bytes[at]) {
                at += 1
            }
            return at < bytes.count ? bytes[at] : nil
        }
    }
}
