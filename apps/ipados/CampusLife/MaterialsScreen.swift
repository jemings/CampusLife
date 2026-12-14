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

/// "Hub의 자료" as the screens observe it: the shelf read from the cache, the open the user started, what is kept
/// offline, and the text of the file open.
@MainActor
final class MaterialsScreen: ObservableObject {
    /// The text of an extraction, as the text pane shows it.
    enum Reading: Equatable {
        case none
        case reading
        /// The Hub has no extraction of this file yet.
        case missing
        /// The extraction did not open, or is not text this build reads.
        case unreadable
        case read(ExtractionText)
    }

    /// What the file open shows besides its page: a slide waiting for the deck's slide count, or a time in a recording.
    enum Place: Equatable {
        case slide(Int64)
        case time(ms: Int64)
    }

    @Published private(set) var shelf = MaterialShelf.Shelf.empty
    @Published private(set) var session: MaterialsModel.Session?
    @Published private(set) var kept: Set<String> = []
    @Published private(set) var text = Reading.none
    @Published private(set) var place: Place?
    /// The slide count of the deck open, from its extraction; nil while unknown.
    @Published private(set) var slides: Int64?
    @Published private(set) var cleared = false

    private let model: MaterialsModel
    private let files: MaterialFiles
    private let link: DeviceLink
    private let work = DispatchQueue(label: "campuslife.materials", qos: .userInitiated)

    init(link: DeviceLink, files: MaterialFiles) {
        self.link = link
        self.files = files
        model = MaterialsModel(
            open: { try files.open($0, large: $1, stopped: $2, progress: $3) },
            run: { work in DispatchQueue.global(qos: .userInitiated).async(execute: work) }
        )
        model.changed = { [weak self] session in
            guard let self else { return }
            Task { @MainActor in self.session = session }
        }
    }

    /// Reads the shelf from the cache again, as after a pass.
    func reload() {
        let link = self.link
        let copies = self.files.copies
        work.async {
            let shelf = MaterialShelf.of((try? link.cached(MaterialShelf.entities)) ?? [])
            let entries = shelf.courses.flatMap(\.entries) + shelf.unfiled
            let kept = Set(entries.compactMap(Self.viewed).filter { copies.isKept($0) })
            Task { @MainActor in
                self.shelf = shelf
                self.kept = kept
            }
        }
    }

    /// The entry whose Attachment is attachmentID, under any course or unfiled.
    func entry(_ attachmentID: String) -> MaterialShelf.Entry? {
        (shelf.courses.flatMap(\.entries) + shelf.unfiled).first { $0.attachment.id == attachmentID }
    }

    func view(_ entry: MaterialShelf.Entry, page: Int = 0) {
        place = nil
        slides = nil
        model.view(entry, page: page)
        readText(of: entry.attachment.blobSHA256)
    }

    /// Where a citation opens (#16 decision 12): the entry point the evidence cards call.
    func open(_ jump: Jump, name: String?) {
        place = nil
        slides = nil
        switch jump {
        case .page(let blob, let page):
            model.cite(blob: blob, name: name, page: page)
            text = .none
        case .slide(let blob, let slide):
            if let shelved = entry(blob: blob) {
                model.view(shelved)
                place = .slide(slide)
                readText(of: blob)
            } else {
                model.cite(blob: blob, name: name, page: 0)
                text = .none
            }
        case .media(let blob, let offsetMs):
            model.cite(blob: blob, name: name, page: 0)
            place = .time(ms: offsetMs)
            text = .none
        case .document(let blob):
            if let shelved = entry(blob: blob) {
                view(shelved)
            } else {
                model.cite(blob: blob, name: name, page: 0)
                text = .none
            }
        }
    }

    /// The page of the slide waiting, once the rendition's pages are known: its page when the deck has as many slides,
    /// else the start.
    func placeSlide(pages: Int) {
        guard case .slide(let slide)? = place, let slides else { return }
        place = nil
        if let page = Jump.slidePage(slide: slide, slides: slides, pages: pages) {
            model.turned(page: page)
            if var now = session {
                now.page = page
                session = now
            }
        }
    }

    func export(_ entry: MaterialShelf.Entry) {
        model.export(.shelved(entry))
    }

    func fetchLarge() { model.fetchLarge() }

    func retry() { model.retry() }

    func close() {
        place = nil
        text = .none
        model.close()
    }

    func lost() { model.lost() }

    func turned(page: Int) { model.turned(page: page) }

    func isKept(_ entry: MaterialShelf.Entry) -> Bool {
        Self.viewed(entry).map(kept.contains) ?? false
    }

    /// Keeps what the entry opens offline, fetching it now; a large one over a costly network waits for its open.
    func keep(_ entry: MaterialShelf.Entry, _ on: Bool) {
        guard let blob = Self.viewed(entry) else { return }
        let files = self.files
        work.async {
            do {
                if on {
                    try files.copies.keep(blob)
                } else {
                    try files.copies.unkeep(blob)
                }
            } catch {
                return
            }
            Task { @MainActor in
                if on {
                    self.kept.insert(blob)
                } else {
                    self.kept.remove(blob)
                }
            }
            if on {
                _ = try? files.open(blob)
            }
        }
    }

    /// "내려받은 자료 지우기": every copy fetched from the Hub, the kept ones too.
    func clear() {
        let files = self.files
        work.async {
            files.clear()
            Task { @MainActor in
                self.kept = []
                self.cleared = true
            }
        }
    }

    func clearedSeen() {
        cleared = false
    }

    private func entry(blob: String) -> MaterialShelf.Entry? {
        (shelf.courses.flatMap(\.entries) + shelf.unfiled).first { $0.attachment.blobSHA256 == blob }
    }

    /// Reads the current extraction of blob, fetching it when no copy is here; a large one over a costly network is not
    /// fetched for this.
    private func readText(of blob: String) {
        text = .reading
        let link = self.link
        let files = self.files
        work.async {
            let rows = (try? link.cached(MaterialShelf.entities)) ?? []
            let read: Reading
            if let content = MaterialShelf.extraction(of: blob, in: rows) {
                if case .ready(let file)? = try? files.open(content), let extraction = try? ExtractionText.read(file) {
                    read = .read(extraction)
                } else {
                    read = .unreadable
                }
            } else {
                read = .missing
            }
            Task { @MainActor in
                self.text = read
                if case .read(let extraction) = read {
                    self.slides = extraction.lastSlide
                }
            }
        }
    }

    nonisolated private static func viewed(_ entry: MaterialShelf.Entry) -> String? {
        switch entry.material {
        case .original(let blob), .rendition(_, let blob): blob
        case .noRendition, .unsupported, .identifying: nil
        }
    }
}
