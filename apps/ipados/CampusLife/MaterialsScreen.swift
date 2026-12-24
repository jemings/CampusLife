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
/// offline, and the text of the file open. ShelfModel reads off the main thread and holds its own lock only for the
/// state in memory, so the state never waits for a reload; a keep waits at most for
/// one listing of the copies folder a reload is making. A clear runs at once even while a kept file is fetched.
@MainActor
final class MaterialsScreen: ObservableObject {
    typealias Reading = ShelfModel.Reading

    /// What the file open shows besides its page: a slide waiting for the deck's slide count, a time in a recording of
    /// a media type, or a photo.
    enum Place: Equatable {
        case slide(Int64)
        case time(ms: Int64, mediaType: String?)
        case picture
    }

    @Published private(set) var shelf = MaterialShelf.Shelf.empty
    @Published private(set) var session: MaterialsModel.Session?
    @Published private(set) var kept: Set<String> = []
    @Published private(set) var text = Reading.none
    /// The transcript of the recording segment open (#16 PR8d decision 7).
    @Published private(set) var transcript = ShelfModel.TranscriptReading.none
    @Published private(set) var place: Place?
    @Published private(set) var cleared = false
    /// Why the last citation asked opened nothing, until the user reads it.
    @Published private(set) var missed: String?

    private let model: MaterialsModel
    private let desk: ShelfModel
    private var clearsSeen = 0

    init(link: DeviceLink, files: MaterialFiles, exports: URL, clearCopies: @escaping @Sendable () -> Void) {
        let run: (@escaping @Sendable () -> Void) -> Void = { work in DispatchQueue.global(qos: .userInitiated).async(execute: work) }
        model = MaterialsModel(open: { try files.open($0, large: $1, stopped: $2, progress: $3) }, run: run)
        desk = ShelfModel(rows: { try link.shelfRows() }, files: files, exports: exports, clearCopies: clearCopies, run: run)
        model.changed = { [weak self] session in
            guard let self else { return }
            Task { @MainActor in self.session = session }
        }
        desk.changed = { [weak self] _ in
            guard let self else { return }
            Task { @MainActor in self.take(self.desk.state) }
        }
    }

    /// The slide count of the deck open, from its extraction; nil while unknown.
    var slides: Int64? {
        if case .read(let extraction) = text { return extraction.lastSlide }
        return nil
    }

    /// Reads the shelf from the cache again, as after a pass.
    func reload() { desk.reload() }

    /// The entry a scene had open: attachmentID under course, or wherever it moved.
    func entry(_ attachmentID: String, under course: String?) -> MaterialShelf.Entry? {
        shelf.entry(attachmentID, under: course)
    }

    func view(_ entry: MaterialShelf.Entry, page: Int = 0) {
        place = nil
        desk.dropTranscript()
        model.view(entry, page: page)
        desk.readText(of: entry.attachment.blobSHA256)
    }

    /// Where a citation opens (#16 decision 12): the entry point the evidence cards call. mediaType is what the cache
    /// says the cited Blob is, so a recording plays from a copy named without an extension (#16 PR8d decision 10).
    func open(_ jump: Jump, name: String?, mediaType: String? = nil) {
        place = nil
        desk.dropTranscript()
        switch jump {
        case .page(let blob, let page):
            model.cite(blob: blob, name: name, page: page)
            desk.dropText()
        case .slide(let blob, let slide):
            if let shelved = entry(blob: blob) {
                model.view(shelved)
                place = .slide(slide)
                desk.readText(of: blob)
            } else {
                model.cite(blob: blob, name: name, page: 0)
                desk.dropText()
            }
        case .media(let blob, let offsetMs):
            model.cite(blob: blob, name: name, page: 0)
            place = .time(ms: offsetMs, mediaType: mediaType)
            desk.dropText()
            desk.readTranscript(of: blob)
        case .picture(let blob):
            model.cite(blob: blob, name: name, page: 0)
            place = .picture
            desk.dropText()
        case .document(let blob):
            if let shelved = entry(blob: blob) {
                view(shelved)
            } else {
                model.cite(blob: blob, name: name, page: 0)
                desk.dropText()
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

    /// A copy of file under name for the save sheet; exported(_:) removes it once the sheet ends.
    func exportCopy(of file: URL, name: String?) -> URL {
        desk.exportCopy(of: file, name: name)
    }

    func exported(_ copy: URL) {
        desk.exported(copy)
    }

    func fetchLarge() { model.fetchLarge() }

    func retry() { model.retry() }

    func close() {
        place = nil
        desk.dropText()
        desk.dropTranscript()
        model.close()
    }

    func lost() { model.lost() }

    func turned(page: Int) { model.turned(page: page) }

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

    /// A citation that opens nothing here: words says why.
    func miss(_ words: String) {
        missed = words
    }

    func missedSeen() {
        missed = nil
    }

    private func take(_ state: ShelfModel.State) {
        shelf = state.shelf
        kept = state.kept
        text = state.text
        transcript = state.transcript
        if state.clears != clearsSeen {
            clearsSeen = state.clears
            cleared = true
        }
    }

    private func entry(blob: String) -> MaterialShelf.Entry? {
        (shelf.courses.flatMap(\.entries) + shelf.unfiled).first { $0.attachment.blobSHA256 == blob }
    }
}
