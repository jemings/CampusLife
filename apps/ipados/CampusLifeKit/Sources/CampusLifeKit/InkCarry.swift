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
    /// Handwriting on the old edition is still on its way from this device: the accept goes after it (rowsThatWait).
    public var isUnsent: Bool
    /// The Hub refused handwriting of this device's on the old edition: it copies none of that.
    public var isRefused = false
    /// The user accepted, and the accept waits for that handwriting, or for an earlier carry onto the old edition.
    public var isWaiting = false
}

extension StoreDatabase {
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
