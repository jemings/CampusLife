import Foundation
import Wire

/// What "Hub의 자료" holds besides the open.
public final class ShelfModel: @unchecked Sendable {
    public enum Reading: Sendable, Hashable {
        case none
        case reading
        case missing
        case unreadable
        case read(ExtractionText)
    }

    public struct State: Sendable, Hashable {
        public var shelf = MaterialShelf.Shelf.empty
        public var kept: Set<String> = []
        public var text = Reading.none
        public var clears = 0
    }

    public var changed: (@Sendable (State) -> Void)?

    public init(
        rows: @escaping @Sendable () throws -> [CachedRow], files: MaterialFiles, exports: URL,
        run: @escaping (@escaping @Sendable () -> Void) -> Void
    ) {}

    public var state: State { State() }

    public func reload() {}

    public func keep(_ entry: MaterialShelf.Entry, _ on: Bool) throws {}

    public func clear() {}

    public func readText(of blob: String) {}

    public func dropText() {}

    public func exportCopy(of file: URL, name: String?) -> URL { file }

    public func exported(_ copy: URL) {}
}
