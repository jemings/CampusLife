import Foundation
import Wire

/// "Hub의 자료" on the iPad, as Android's ui/MaterialsModel: the one open the user started, as a Session.
public final class MaterialsModel: @unchecked Sendable {
    public typealias Open = @Sendable (
        _ sha256: String, _ large: Bool, _ stopped: () -> Bool, _ progress: (MaterialFiles.Opened) -> Void
    ) throws -> MaterialFiles.Opened

    public enum Purpose: Sendable, Hashable {
        case view
        case export
    }

    /// What an open is of.
    public enum Subject: Sendable, Hashable {
        case shelved(MaterialShelf.Entry)
        case cited(blob: String, name: String?)

        public var name: String? {
            switch self {
            case .shelved(let entry): entry.attachment.originalFilename
            case .cited(_, let name): name
            }
        }
    }

    /// Where an open stands, as the screen shows it.
    public enum Step: Sendable, Hashable {
        case fetching(bytes: Int64?, of: Int64?)
        case showing(URL, attempt: Int)
        case unavailable(MaterialFiles.Reason)
        case large(bytes: Int64)
        case choosing(URL)
    }

    public struct Session: Sendable, Hashable {
        public var subject: Subject
        public var purpose: Purpose
        public var step: Step
        public var page: Int
    }

    public var changed: (@Sendable (Session?) -> Void)?

    public init(open: @escaping Open, run: @escaping (@escaping @Sendable () -> Void) -> Void) {}

    public var session: Session? { nil }

    public func view(_ entry: MaterialShelf.Entry, page: Int = 0) {}

    public func cite(blob: String, name: String?, page: Int) {}

    public func export(_ subject: Subject) {}

    public func fetchLarge() {}

    public func retry() {}

    public func close() {}

    public func lost() {}

    public func turned(page: Int) {}
}
