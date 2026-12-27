import CampusLifeKit
import Combine
import Foundation
import Network
import Wire

/// Whether the path to the Hub costs the user data, as NWPath.isExpensive tells (#76 decision 4): a cellular link, or
/// a hotspot shared from a phone. Until the first path comes it counts as costly, so a large Blob asks first.
final class NetworkCost: @unchecked Sendable {
    private let monitor = NWPathMonitor()
    private let lock = NSLock()
    private var expensive = true

    init() {
        monitor.pathUpdateHandler = { [weak self] path in
            self?.set(path.isExpensive)
        }
        monitor.start(queue: DispatchQueue(label: "campuslife.network"))
    }

    var isExpensive: Bool {
        lock.lock()
        defer { lock.unlock() }
        return expensive
    }

    private func set(_ value: Bool) {
        lock.lock()
        expensive = value
        lock.unlock()
    }
}

enum Mut { static func on(_ name: String) -> Bool { ProcessInfo.processInfo.environment["MUT"] == name } }

/// "Hub의 자료" as every window shows it alike: the shelf read from the cache and what is kept offline. ShelfModel reads off
/// the main thread and holds its own lock only for the state in memory, so the state never waits for a reload; a keep waits
/// at most for one listing of the copies folder a reload is making. A clear runs at once even while a kept file is fetched.
/// What a window has open is in the ViewerScreen it makes here.
@MainActor
final class MaterialsScreen: ObservableObject {
    @Published private(set) var shelf = MaterialShelf.Shelf.empty
    @Published private(set) var kept: Set<String> = []
    @Published private(set) var cleared = false

    private let desk: ShelfModel
    private let sound = SoundDesk()
    private var clearsSeen = 0

    init(link: DeviceLink, files: MaterialFiles, exports: URL, clearCopies: @escaping @Sendable () -> Void) {
        self.exports = exports
        desk = ShelfModel(
            rows: { try link.shelfRows() }, files: files, exports: exports, clearCopies: clearCopies,
            run: { work in DispatchQueue.global(qos: .userInitiated).async(execute: work) }
        )
        desk.changed = { [weak self] _ in
            guard let self else { return }
            Task { @MainActor in self.take(self.desk.state) }
        }
    }

    /// What a window has open of its own, with its handwriting from works.
    func window(works: InkWorks) -> ViewerScreen {
        if Mut.on("clearsExports") { try? FileManager.default.removeItem(at: exports) }
        if Mut.on("shared") {
            let one = shared ?? ViewerScreen(window: desk.window(), works: works, sound: sound)
            shared = one
            return one
        }
        let made = ViewerScreen(window: desk.window(), works: works, sound: sound)
        every.append { [weak made] in made?.close(.view) }
        made.closesAll = { [weak self] in
            guard let self, !closing else { return }
            closing = true
            every.forEach { $0() }
            closing = false
        }
        return made
    }
    private var shared: ViewerScreen?
    private var closing = false
    private var every: [() -> Void] = []
    private let exports: URL

    /// Reads the shelf from the cache again, as after a pass.
    func reload() { desk.reload() }

    /// The entry a scene had open: attachmentID under course, or wherever it moved.
    func entry(_ attachmentID: String, under course: String?) -> MaterialShelf.Entry? {
        shelf.entry(attachmentID, under: course)
    }

    func isKept(_ entry: MaterialShelf.Entry) -> Bool {
        entry.viewedBlob.map(kept.contains) ?? false
    }

    /// Keeps what the entry opens offline, fetching it now; a large one over a costly network waits for its open.
    func keep(_ entry: MaterialShelf.Entry, _ on: Bool) {
        try? desk.keep(entry, on)
    }

    /// "내려받은 자료 지우기": every copy fetched from the Hub, the kept ones too. Off the main thread, as it waits for what is
    /// being saved or cleaned up now; cleared tells when it is done.
    func clear() {
        DispatchQueue.global(qos: .userInitiated).async { [desk] in desk.clear() }
    }

    /// The name of the document that opens as the PDF blob.
    func name(of blob: String) -> String? {
        (shelf.courses.flatMap(\.entries) + shelf.unfiled).first { $0.viewedBlob == blob }?.attachment.originalFilename
    }

    func clearedSeen() {
        cleared = false
    }

    private func take(_ state: ShelfModel.State) {
        shelf = state.shelf
        kept = state.kept
        if state.clears != clearsSeen {
            clearsSeen = state.clears
            cleared = true
        }
    }
}
