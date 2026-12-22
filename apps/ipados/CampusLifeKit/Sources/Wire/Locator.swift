/// locator/locator: one place in an original (D13, E17), as the Hub sent it. Each known kind is typed; a kind this
/// build does not know is `unknown`, kept whole. Pages and slides count from 1, other indexes from 0. v may grow, and a
/// known kind of a later v reads as its kind.
public enum Locator: Sendable, Hashable {
    case pdfPage(blob: String, page: Int64, box: [JSONValue]?)
    case slide(blob: String, slide: Int64, shape: Int64?)
    case docPath(blob: String, headingPath: [String], blockIndex: UInt64)
    case sheetRange(blob: String, sheet: String?, a1: String)
    /// A span, or with startMs = endMs an instant, of the timeline its anchor names (D15, D33).
    case mediaTime(anchor: MediaAnchor, startMs: Int64, endMs: Int64)
    case imageRegion(blob: String, box: [JSONValue])
    case webSnapshot(blob: String, url: String, anchor: String?)
    case lineRange(blob: String, startLine: Int64, endLine: Int64)
    case archiveMember(blob: String, member: [String])
    case document(blob: String)
    /// Handwriting on a page of the PDF blob: the layer, and by its sha256 the revision that was read (D42).
    case annotation(blob: String, page: Int64, layer: String, strokes: String, box: [JSONValue]?)
    /// A kind this build does not know: shown as evidence of its Blob when it has one (HARNESS "Locator·Suggestion").
    case unknown(kind: String, members: [String: JSONValue])

    public static func read(_ json: [String: JSONValue]) throws -> Locator {
        let members = Members(json: json)
        let kind = try members.string("kind")
        switch kind {
        case "pdf_page":
            return try .pdfPage(blob: members.string("blob"), page: members.integer("page"), box: members.optionalArray("box"))
        case "slide":
            return try .slide(blob: members.string("blob"), slide: members.integer("slide"), shape: members.optionalInteger("shape"))
        case "doc_path":
            return try .docPath(
                blob: members.string("blob"), headingPath: members.strings("heading_path"),
                blockIndex: members.nonNegativeInteger("block_index")
            )
        case "sheet_range":
            return try .sheetRange(blob: members.string("blob"), sheet: members.optionalString("sheet"), a1: members.string("a1"))
        case "media_time":
            return try .mediaTime(anchor: members.mediaAnchor(), startMs: members.integer("start_ms"), endMs: members.integer("end_ms"))
        case "image_region":
            return try .imageRegion(blob: members.string("blob"), box: members.array("box"))
        case "web_snapshot":
            return try .webSnapshot(blob: members.string("blob"), url: members.string("url"), anchor: members.optionalString("anchor"))
        case "line_range":
            return try .lineRange(blob: members.string("blob"), startLine: members.integer("start_line"), endLine: members.integer("end_line"))
        case "archive_member":
            return try .archiveMember(blob: members.string("blob"), member: members.strings("member"))
        case "document":
            return try .document(blob: members.string("blob"))
        case "annotation":
            return try .annotation(
                blob: members.string("blob"), page: members.integer("page"), layer: members.string("layer"),
                strokes: members.string("strokes"), box: members.optionalArray("box")
            )
        default:
            return .unknown(kind: kind, members: json)
        }
    }

    /// The Blob the place is in: nil only for a media_time on a Capture's recording, or an unknown kind without one.
    public var blob: String? {
        switch self {
        case .pdfPage(let blob, _, _), .slide(let blob, _, _), .docPath(let blob, _, _), .sheetRange(let blob, _, _),
             .imageRegion(let blob, _), .webSnapshot(let blob, _, _), .lineRange(let blob, _, _), .archiveMember(let blob, _),
             .document(let blob), .annotation(let blob, _, _, _, _):
            return blob
        case .mediaTime(.blob(let blob), _, _):
            return blob
        case .mediaTime(.capture, _, _):
            return nil
        case .unknown(_, let members):
            if case .string(let blob)? = members["blob"] { return blob }
            return nil
        }
    }

    /// Where the Locator points, as a person reads it (#9 decision 10).
    public func text(_ words: LocatorWords) -> String {
        switch self {
        case .pdfPage(_, let page, let box), .annotation(_, let page, _, _, let box):
            return words.page(page) + (box == nil ? "" : words.partOfPage)
        case .slide(_, let slide, let shape):
            return words.slide(slide) + (shape.map(words.shape) ?? "")
        case .docPath(_, let headingPath, let blockIndex):
            let paragraph = words.paragraph(blockIndex + 1)
            return headingPath.isEmpty ? paragraph : "§ \(headingPath.joined(separator: " › ")) \(paragraph)"
        case .sheetRange(_, let sheet, let a1):
            return sheet.map { "\($0)!\(a1)" } ?? a1
        case .mediaTime(_, let startMs, let endMs):
            let start = clock(startMs)
            let end = clock(endMs)
            return start == end ? start : "\(start)–\(end)"
        case .imageRegion:
            return words.partOfImage
        case .webSnapshot(_, let url, let anchor):
            return url + (anchor.map { "#\($0)" } ?? "")
        case .lineRange(_, let startLine, let endLine):
            return startLine == endLine ? words.line(startLine) : words.lines(startLine, endLine)
        case .archiveMember(_, let member):
            return member.joined(separator: " › ")
        case .document:
            return words.wholeFile
        case .unknown(let kind, _):
            return words.unknownKind(kind)
        }
    }
}

/// The timeline a media_time is on: a Capture's recording (capture) or a Blob's own timeline (blob).
public enum MediaAnchor: Sendable, Hashable {
    case capture(String)
    case blob(String)
}

/// The words a screen puts around a place's numbers and names. The rule that arranges them is the contract's
/// locator_text vectors (#64 decision 6), which hold the Hub's English words; a screen passes its own.
public struct LocatorWords: Sendable {
    public var page: @Sendable (Int64) -> String
    public var partOfPage: String
    public var slide: @Sendable (Int64) -> String
    public var shape: @Sendable (Int64) -> String
    /// The paragraph under the headings of a doc_path, counted from 1: up to 2^63, past an Int64.
    public var paragraph: @Sendable (UInt64) -> String
    public var line: @Sendable (Int64) -> String
    public var lines: @Sendable (Int64, Int64) -> String
    public var partOfImage: String
    public var wholeFile: String
    public var unknownKind: @Sendable (String) -> String

    public init(
        page: @escaping @Sendable (Int64) -> String,
        partOfPage: String,
        slide: @escaping @Sendable (Int64) -> String,
        shape: @escaping @Sendable (Int64) -> String,
        paragraph: @escaping @Sendable (UInt64) -> String,
        line: @escaping @Sendable (Int64) -> String,
        lines: @escaping @Sendable (Int64, Int64) -> String,
        partOfImage: String,
        wholeFile: String,
        unknownKind: @escaping @Sendable (String) -> String
    ) {
        self.page = page
        self.partOfPage = partOfPage
        self.slide = slide
        self.shape = shape
        self.paragraph = paragraph
        self.line = line
        self.lines = lines
        self.partOfImage = partOfImage
        self.wholeFile = wholeFile
        self.unknownKind = unknownKind
    }
}

/// HH:MM:SS of whole seconds; the hours grow past two digits.
private func clock(_ milliseconds: Int64) -> String {
    let seconds = milliseconds / 1000
    return [seconds / 3600, seconds / 60 % 60, seconds % 60]
        .map { $0 < 10 ? "0\($0)" : "\($0)" }
        .joined(separator: ":")
}

/// The members of a Locator the Hub sent, each read as the type its kind gives it.
private struct Members {
    let json: [String: JSONValue]

    func string(_ name: String) throws -> String {
        guard let value = try optionalString(name) else { throw WireFormatError("a Locator without \(name)") }
        return value
    }

    func optionalString(_ name: String) throws -> String? {
        switch json[name] {
        case nil: return nil
        case .string(let value)?: return value
        default: throw WireFormatError("a Locator whose \(name) is not a string")
        }
    }

    func integer(_ name: String) throws -> Int64 {
        guard let value = try optionalInteger(name) else { throw WireFormatError("a Locator without \(name)") }
        return value
    }

    func optionalInteger(_ name: String) throws -> Int64? {
        switch json[name] {
        case nil: return nil
        case .integer(let value)?: return value
        default: throw WireFormatError("a Locator whose \(name) is not an integer")
        }
    }

    func nonNegativeInteger(_ name: String) throws -> UInt64 {
        guard let value = try UInt64(exactly: integer(name)) else { throw WireFormatError("a Locator whose \(name) is negative") }
        return value
    }

    func array(_ name: String) throws -> [JSONValue] {
        guard let value = try optionalArray(name) else { throw WireFormatError("a Locator without \(name)") }
        return value
    }

    func optionalArray(_ name: String) throws -> [JSONValue]? {
        switch json[name] {
        case nil: return nil
        case .array(let value)?: return value
        default: throw WireFormatError("a Locator whose \(name) is not an array")
        }
    }

    /// capture and blob are two members of a media_time, of which exactly one is there.
    func mediaAnchor() throws -> MediaAnchor {
        switch try (optionalString("capture"), optionalString("blob")) {
        case (let capture?, nil): return .capture(capture)
        case (nil, let blob?): return .blob(blob)
        default: throw WireFormatError("a media_time has exactly one of capture and blob")
        }
    }

    func strings(_ name: String) throws -> [String] {
        try array(name).map { element in
            guard case .string(let value) = element else { throw WireFormatError("a Locator whose \(name) holds a non-string") }
            return value
        }
    }
}
