import Foundation
import Wire

/// What one window has open of "Hub의 자료" (#178 decision 5): the document, photo or recording, its page or time, its text or
/// transcript, and why something did not open. It lasts as long as its window, whatever the window shows: only close or
/// another open ends what is open. What it saves elsewhere is a session of its own, so saving one file leaves the one open
/// as it is. The shelf and the copies are the device's (ShelfModel).
public final class ViewerWindow: @unchecked Sendable {
    /// The text of an extraction, as the text pane shows it.
    public enum Reading: Sendable, Hashable {
        case none
        case reading
        /// The Hub has no extraction of this file yet.
        case missing
        /// The extraction did not open, or is not text this build reads.
        case unreadable
        case read(ExtractionText)
    }

    /// The current transcript of the audio segment open (#16 PR8d decision 7).
    public enum TranscriptReading: Sendable, Hashable {
        case none
        case reading
        /// The Hub has no transcript of this segment yet.
        case missing
        /// The transcript did not open, or is no body this build reads.
        case unreadable
        case read(Transcript)
    }

    public struct State: Sendable, Hashable {
        /// What is open to view.
        public fileprivate(set) var open: MaterialsModel.Session?
        /// What is on its way to the save sheet.
        public fileprivate(set) var saving: MaterialsModel.Session?
        public fileprivate(set) var text = Reading.none
        public fileprivate(set) var transcript = TranscriptReading.none
        /// Why the last citation asked opened nothing, until the user reads it.
        public fileprivate(set) var missed: String?
        /// How what is open stands to the screen beside it; nil while nothing is open.
        public var stand: StudyPanes.Stand? { open == nil ? nil : stood }
        fileprivate var stood = StudyPanes.Stand.beside
    }

    /// Called after each change of state, on the thread that changed it.
    public var changed: (@Sendable () -> Void)?

    private let shelf: ShelfModel
    private let rows: @Sendable () throws -> [CachedRow]
    private let files: MaterialFiles
    private let run: (@escaping @Sendable () -> Void) -> Void
    private let viewing: MaterialsModel
    private let saving: MaterialsModel
    /// Held only for the state in memory; a session changes it while its model's lock is held, never the other way round.
    private let lock = NSRecursiveLock()
    private var current = State()
    /// Which read is the latest: an earlier one that ends later shows nothing.
    private var textReads = 0
    private var transcriptReads = 0
    /// The copies this window's save sheets have.
    private var copies: Set<URL> = []

    init(
        shelf: ShelfModel, rows: @escaping @Sendable () throws -> [CachedRow], files: MaterialFiles,
        run: @escaping (@escaping @Sendable () -> Void) -> Void
    ) {
        self.shelf = shelf
        self.rows = rows
        self.files = files
        self.run = run
        let open: MaterialsModel.Open = { try files.open($0, large: $1, stopped: $2, progress: $3) }
        viewing = MaterialsModel(open: open, run: run)
        saving = MaterialsModel(open: open, run: run)
        viewing.changed = { [weak self] session in
            self?.update {
                $0.open = session
                if session == nil { $0.stood = .beside }
            }
        }
        saving.changed = { [weak self] session in self?.update { $0.saving = session } }
    }

    /// The window is gone: what it fetched stops, and the copies of its save sheets go.
    deinit {
        viewing.close()
        saving.close()
        copies.forEach(shelf.exported)
    }

    public var state: State {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    // MARK: opening

    /// Opens what entry opens, at page; nothing changes when it opens nothing.
    public func view(_ entry: MaterialShelf.Entry, page: Int = 0) {
        view(entry, page: page, at: nil)
        shelf.opened(in: self)
    }

    private func view(_ entry: MaterialShelf.Entry, page: Int = 0, at place: MaterialsModel.Place?) {
        guard entry.viewedBlob != nil else { return }
        update { $0.stood = .beside }
        dropTranscript()
        viewing.view(entry, page: page, at: place)
        readText(of: entry.attachment.blobSHA256)
    }

    /// Where a citation opens (#16 decision 12): the entry point the evidence cards call. mediaType is what the cache
    /// says the cited Blob is, so a recording plays from a copy named without an extension (#16 PR8d decision 10).
    public func open(_ jump: Jump, name: String?, mediaType: String? = nil) {
        let shelved = entry(blob: jump.blob)
        switch jump {
        case .document:
            if let shelved { view(shelved) } else { cite(jump.blob, name) }
        case .page(_, let page):
            cite(jump.blob, name, page: page)
        case .slide(_, let slide):
            if let shelved { view(shelved, at: .slide(slide)) } else { cite(jump.blob, name) }
        case .media(_, let offsetMs):
            cite(jump.blob, name, at: .time(ms: offsetMs, mediaType: mediaType))
            readTranscript(of: jump.blob)
        case .picture:
            cite(jump.blob, name, at: .picture)
        }
        shelf.opened(in: self)
    }

    private func cite(_ blob: String, _ name: String?, page: Int = 0, at place: MaterialsModel.Place? = nil) {
        update { $0.stood = .beside }
        dropText()
        dropTranscript()
        viewing.cite(blob: blob, name: name, page: page, at: place)
    }

    private func entry(blob: String) -> MaterialShelf.Entry? {
        let shelf = shelf.state.shelf
        return (shelf.courses.flatMap(\.entries) + shelf.unfiled).first { $0.attachment.blobSHA256 == blob }
    }

    /// A citation that opens nothing here: words says why.
    public func miss(_ words: String) {
        update { $0.missed = words }
    }

    public func missedSeen() {
        update { $0.missed = nil }
    }

    // MARK: the document and the screen

    /// The user went to a screen: it comes before the document where there is room for one, and beside it where for two.
    public func showScreen() {
        update { if $0.open != nil { $0.stood = .behind } }
    }

    /// The user goes back to the document.
    public func showDocument() {
        update { if $0.stood == .behind { $0.stood = .beside } }
    }

    /// Gives the document the whole detail, or the screen its place beside it again.
    public func showAlone(_ alone: Bool) {
        update { if $0.open != nil { $0.stood = alone ? .alone : .beside } }
    }

    // MARK: what is open

    /// The viewer read the PDF, of pages pages: a slide waiting goes to its page once the deck's slide count is known too.
    public func opened(pages: Int) {
        viewing.opened(pages: pages)
        placeSlide()
    }

    /// The page of the slide waiting: its page when the deck has as many slides as the rendition pages, else the start.
    private func placeSlide() {
        let now = state
        guard let open = now.open, case .slide(let slide)? = open.place, let pages = open.pages, case .read(let text) = now.text,
              let slides = text.lastSlide
        else { return }
        viewing.placed(Jump.slidePage(slide: slide, slides: slides, pages: pages), in: open.id)
    }

    /// The reader turned to page, from 0.
    public func turned(page: Int) { viewing.turned(page: page) }

    /// The user asks for page, from 0.
    public func go(to page: Int) { viewing.go(to: page) }

    /// Shows the text of the file open, or the file.
    public func show(text: Bool) { viewing.show(text: text) }

    /// The viewer found the file it was given gone, as after a clear.
    public func lost() { viewing.lost() }

    // MARK: saving elsewhere

    public func export(_ entry: MaterialShelf.Entry) {
        saving.export(.shelved(entry))
        shelf.opened(in: self)
    }

    /// A copy of file under name for the save sheet; exported(_:) removes it once the sheet ends.
    public func exportCopy(of file: URL, name: String?) -> URL {
        let copy = shelf.exportCopy(of: file, name: name)
        lock.lock()
        defer { lock.unlock() }
        copies.insert(copy)
        return copy
    }

    public func exported(_ copy: URL) {
        shelf.exported(copy)
        lock.lock()
        defer { lock.unlock() }
        copies.remove(copy)
    }

    // MARK: either

    private func session(_ purpose: MaterialsModel.Purpose) -> MaterialsModel {
        switch purpose {
        case .view: viewing
        case .export: saving
        }
    }

    public func fetchLarge(_ purpose: MaterialsModel.Purpose) { session(purpose).fetchLarge() }

    public func retry(_ purpose: MaterialsModel.Purpose) { session(purpose).retry() }

    public func close(_ purpose: MaterialsModel.Purpose) {
        if purpose == .view {
            dropText()
            dropTranscript()
        }
        session(purpose).close()
    }

    // MARK: what is no longer the Hub's

    /// What is open here and what is on its way elsewhere now.
    var sessions: [MaterialsModel.Session] { [viewing.session, saving.session].compactMap(\.self) }

    /// The Hub purged what session is of: nothing of it is shown any more, and the state says why.
    func purged(_ session: MaterialsModel.Session) {
        self.session(session.purpose).purged(session.id)
        guard state.open?.step == .purged else { return }
        dropText()
        dropTranscript()
    }

    /// The user moved to another Hub: nothing of the one before is shown any more, and nothing was deleted.
    func hubMoved() {
        dropText()
        dropTranscript()
        viewing.hubMoved()
        saving.hubMoved()
        missedSeen()
    }

    // MARK: the text and the transcript

    /// Reads the current extraction of blob, fetching it when no copy is here; a large one over a metered network is
    /// not fetched for this.
    private func readText(of blob: String) {
        let mine = bump(\.textReads)
        update { $0.text = .reading }
        let (rows, files) = (rows, files)
        run { [weak self] in
            let read: Reading
            if let content = MaterialShelf.extraction(of: blob, in: (try? rows()) ?? []) {
                if case .ready(let file)? = try? files.open(content), let text = try? ExtractionText.read(file) {
                    read = .read(text)
                } else {
                    read = .unreadable
                }
            } else {
                read = .missing
            }
            self?.update(if: { $0.textReads == mine }) { $0.text = read }
            self?.placeSlide()
        }
    }

    /// Reads the current transcript of the audio segment blob, fetching it when no copy is here.
    private func readTranscript(of blob: String) {
        let mine = bump(\.transcriptReads)
        update { $0.transcript = .reading }
        let (rows, files) = (rows, files)
        run { [weak self] in
            let read: TranscriptReading
            if let content = Lectures.transcript(of: blob, in: (try? rows()) ?? []) {
                if case .ready(let file)? = try? files.open(content, large: true), let data = try? Data(contentsOf: file),
                   let body = try? ArtifactBody.read(data) {
                    read = .read(Transcript(body, segment: blob))
                } else {
                    read = .unreadable
                }
            } else {
                read = .missing
            }
            self?.update(if: { $0.transcriptReads == mine }) { $0.transcript = read }
        }
    }

    /// The file closed: a read still running shows nothing.
    private func dropText() {
        _ = bump(\.textReads)
        update { $0.text = .none }
    }

    /// The recording closed: a read of its transcript still running shows nothing.
    private func dropTranscript() {
        _ = bump(\.transcriptReads)
        update { $0.transcript = .none }
    }

    private func bump(_ reads: ReferenceWritableKeyPath<ViewerWindow, Int>) -> Int {
        lock.lock()
        defer { lock.unlock() }
        self[keyPath: reads] += 1
        return self[keyPath: reads]
    }

    /// Writes change into the state, unless isLatest, asked under the lock, says the work writing is no longer the latest.
    private func update(if isLatest: (ViewerWindow) -> Bool = { _ in true }, _ change: (inout State) -> Void) {
        lock.lock()
        let before = current
        guard isLatest(self) else { return lock.unlock() }
        change(&current)
        let changed = current == before ? nil : changed
        lock.unlock()
        changed?()
    }
}
