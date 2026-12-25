import Foundation
import Wire

/// What a carry_ink would copy, by the layers this device was told of: the Hub copies what it holds as it accepts.
public struct InkCarry: Sendable, Hashable {
    /// The names of the two files; nil for one without a name here.
    public var from: String?
    public var to: String?
    /// The pages of the old edition with handwriting, and those of them the new edition has handwriting on too.
    public var pages: Int
    public var met: Int
    /// Handwriting on the old edition is still on its way from this device: the accept goes after it (carriesThatWait).
    public var isUnsent: Bool
    /// The Hub refused handwriting of this device's on the old edition: it copies none of that.
    public var isRefused = false
}

/// The member the device adds to result of an accept of a carry_ink that goes to a restored Hub: the PDF it carries from.
/// Only the Suggestion says it, which goes with the cache.
private let carriedFrom = "carry_from"

extension OutboxRow {
    var notedCarry: String? {
        guard op == "suggestion.accept", let result, case .object(let members)? = try? jsonValue(JSONValue.self, from: result),
              case .string(let from)? = members[carriedFrom]
        else { return nil }
        return from
    }
}

extension StoreDatabase {
    /// The seqs of the accepts of a carry_ink that may not go now: the Hub copies what it holds as it accepts, and
    /// handwriting this device made on the old edition before is not answered yet. Each ends with the answer to that, a
    /// refusal too. What was written after the accept is none of it, as a Hub restored from before both would copy more.
    func carriesThatWait() throws -> Set<Int64> {
        let accepts = try outboxRows(in: [.pending], entity: EntityName.suggestion.rawValue).compactMap { row in
            try carrySource(of: row).map { (seq: row.seq, from: $0) }
        }
        if accepts.isEmpty { return [] }
        let saves = try inkRows(in: unsentStates).compactMap { row in row.savedLayer.map { (seq: row.seq, target: $0.layer.targetBlobSHA256) } }
        return Set(accepts.filter { accept in saves.contains { $0.seq < accept.seq && $0.target == accept.from } }.map(\.seq))
    }

    /// The PDF that the accept of a carry_ink in row carries from; nil for any other row.
    func carrySource(of row: OutboxRow) throws -> String? {
        guard row.op == "suggestion.accept" else { return nil }
        if let noted = row.notedCarry { return noted }
        guard let cached = try cached(entity: EntityName.suggestion.rawValue, id: row.entityID),
              let suggestion = try? Suggestion.read(jsonValue([String: JSONValue].self, from: cached.data)),
              case .inkCarry(let from, _) = suggestion.proposal()
        else { return nil }
        return from
    }

    func noteCarry(from pdf: String, seq: Int64) throws {
        try connection.run(
            "UPDATE mutation_outbox SET result = json_set(COALESCE(result, '{}'), '$.\(carriedFrom)', ?) WHERE seq = ?",
            [.text(pdf), .integer(seq)]
        )
    }

    func inkCarry(from: String, to: String, written: [WrittenInk.Note]) throws -> InkCarry {
        let (old, new) = try (pagesWithInk(on: from), pagesWithInk(on: to))
        return InkCarry(
            from: try fileName(of: from), to: try fileName(of: to), pages: old.count, met: old.intersection(new).count,
            isUnsent: try written.contains { $0.page.target == from }
                || inkRows(in: unsentStates).contains { $0.savedLayer?.layer.targetBlobSHA256 == from },
            isRefused: try refusedInkRows(written: written).contains { $0.savedLayer?.layer.targetBlobSHA256 == from }
        )
    }

    private func pagesWithInk(on pdf: String) throws -> Set<Int64> {
        let layers = try cached(entity: EntityName.annotationLayer.rawValue, holding: pdf)
            .compactMap { try? jsonValue(AnnotationLayer.self, from: $0.data) }
        return Set(layers.filter { $0.targetBlobSHA256 == pdf && $0.hasInk && $0.adoptedBy == nil }.map(\.pageNumber))
    }

    /// As MaterialShelf.named finds it, the file of a rendition by the rendition's subject.
    private func fileName(of pdf: String) throws -> String? {
        let made = try cached(entity: EntityName.artifact.rawValue, holding: pdf)
        var rows = try cached(entity: EntityName.attachment.rawValue, holding: pdf) + made
        for artifact in made {
            guard case .string(let subject)? = try? jsonValue([String: JSONValue].self, from: artifact.data)["subject_ref"],
                  subject.hasPrefix("blob:")
            else { continue }
            rows += try cached(entity: EntityName.attachment.rawValue, holding: String(subject.dropFirst("blob:".count)))
        }
        return MaterialShelf.named(pdf, in: rows).name
    }
}
