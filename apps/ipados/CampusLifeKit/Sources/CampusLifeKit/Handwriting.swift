import Foundation
import Wire

/// The write seam of handwriting (#17, D42): what this device writes on a page goes through here into the Outbox, and what
/// a page shows is the Hub's layers with this device's unanswered Mutations laid over them. It knows strokes.v1 and files,
/// and nothing of PencilKit. wrote runs after each call that queued a Mutation.
///
/// Per page at most one save waits for its answer; what the user writes meanwhile is one held save, each new one taking the
/// place of the one before. A save is never changed once it may have been sent: another Mutation takes its place.
///
/// A pass holds the store while it waits for the Hub, which may be a laptop that sleeps. save, adopt, shown and refused do
/// not wait for it: what is written is on the disk first (WrittenInk), shown from there, and queued at the next hold of the
/// store (InkQueue). goOn, resolve, saveAgain and discard are acts on what the store holds, and wait.
public final class Handwriting: @unchecked Sendable {
    /// A layer as a page draws it.
    public struct Layer: Sendable, Hashable, Identifiable {
        public let id: String
        public let page: InkPage
        public let drawing: String
        public let strokes: String
        /// Whether this device wrote it, and goes on in it. What it wrote before it was paired again is another Device's.
        public let isOwn: Bool
        /// The layer this one was written beside without either knowing of the other; the user is asked which to keep.
        public let conflictOf: String?

        func beside(_ other: String?) -> Layer {
            Layer(id: id, page: page, drawing: drawing, strokes: strokes, isOwn: isOwn, conflictOf: other)
        }
    }

    /// Where the editing canvas goes on: a layer, and the strokes the drawing in the canvas was made from. The layer is one
    /// the Hub has, or gets with the first save of the page. For a sibling the Hub has not made yet it is the one it will
    /// stand beside, and the strokes tell the Hub which of the family is meant: the save that makes the sibling may still be
    /// replaced or taken back, and its id would go with it.
    public struct Canvas: Sendable, Hashable {
        public let layerID: String
        public let strokes: String
    }

    /// A save the Hub refused, as the page and "확인 필요" show it. It stays until the user saves it again or drops it.
    public struct Refused: Sendable, Hashable, Identifiable {
        public let seq: Int64
        /// The refusal that "버리기" asks about.
        let refusalID: RefusalID?
        public let page: InkPage
        public let drawing: String
        public let strokes: String
        public let refusal: Rejection
        public let answeredAtMs: Int64?
        /// Whether a file the Hub needs for it is gone from this device: its drawing, its strokes, or the PDF.
        public let lacksFiles: Bool
        /// Whether its drawing and strokes are here: without them it can only be dropped.
        public let isSavable: Bool
        /// The PDF is here for its sake alone and goes with it.
        public let takesPDF: Bool

        public var id: Int64 { seq }

        /// What the question before "버리기" says goes.
        public var warning: String {
            var lines = [
                "이 iPad에만 있는 필기입니다. 버리면 되찾을 수 없습니다.",
                "열린 필기에 그 획이 보이면, 더 쓸 때 다시 저장됩니다.",
            ]
            if let behind = refusalID?.behind.count, behind > 0 {
                lines.append("이어 쓰기 전에 저장했다가 함께 거절된 필기 \(behind)개도 지워집니다.")
            }
            if takesPDF {
                lines.append("이 필기만 쓰는 PDF도 이 iPad에서 지워지고, 다른 곳에 사본이 없으면 되찾을 수 없습니다.")
            }
            return lines.joined(separator: "\n")
        }

        /// Why, in the user's words.
        public var text: String {
            switch refusal {
            case .reason(.linkTargetMissing), .reason(.deleted):
                "Hub가 이 필기를 받지 않았습니다. 필기한 PDF가 Hub에서 완전히 지워졌습니다. 필기는 이 기기에만 있습니다."
            case .ofHubLeft:
                "\(refusal.text)" + (lacksFiles ? " 필기한 PDF나 필기 파일이 이 기기에 없습니다." : "")
                    + (isSavable ? " '다시 저장'을 누르면 지금 Hub로 보내고, '버리기'를 누르면 지웁니다." : "") + " 필기는 이 기기에만 있습니다."
            case .blobs, .unanswered:
                lacksFiles
                    ? "Hub가 이 필기를 받지 못했습니다. 필기한 PDF나 필기 파일이 이 기기에 없습니다. 필기는 이 기기에만 있습니다."
                    : "Hub가 이 필기를 받지 못했습니다. 필기는 이 기기에만 있습니다."
            default:
                "Hub가 이 필기를 받지 않았습니다. \(refusal.text) 필기는 이 기기에만 있습니다."
            }
        }
    }

    public struct Shown: Sendable, Hashable {
        /// In the order of their ids, which nothing but the drawing order depends on.
        public let layers: [Layer]
        /// Where this device goes on; nil when it has written nothing here.
        public let canvas: Canvas?
        /// The layer that is in.
        let own: String?
        /// The refused handwriting of the page, the latest first. It is in no layer.
        public let refused: [Refused]
        /// A save of this device's is laid over what the Hub last told of. One still here may be joined with what is written
        /// next, and the Hub gives a sibling an id of its own, so neither is to be named to it yet.
        public let isAhead: Bool

        /// The layers that wait for the user to choose, each beside the one it conflicts with.
        public var conflicts: [(sibling: Layer, original: Layer)] {
            layers.compactMap { sibling in
                layers.first { $0.id == sibling.conflictOf }.map { (sibling, $0) }
            }
        }
    }

    /// What "이어 쓰기" on another Device's layer came to. Nothing was done but on done.
    public enum Adopted: Sendable, Hashable {
        /// Where a canvas on the copy goes on.
        case done(Canvas)
        /// The page does not show the layer as the user saw it any more.
        case changed
        /// The page is written on now (Writing): what a canvas still hands over would be of another layer.
        case isWrittenOn
        /// The user left before the files were here.
        case left
        case newer
        case unavailable(MaterialFiles.Reason)
    }

    /// What a choice between two layers came to. Nothing was done but on done.
    public enum Chosen: Sendable, Hashable {
        case done
        /// The page does not show the two as the user saw them any more: to be asked again.
        case changed
        /// The page is written on now (Writing): a canvas may still go on from the one that would go.
        case isWrittenOn
        /// Only one was to stay, and the user has not seen both.
        case unseen
        /// The Hub has yet to take, or to tell of, what this device wrote on the page (Shown.isAhead).
        case isAhead
    }

    /// The layer holds what this app does not know, as a newer one wrote it: it is drawn, and not written on.
    public struct NewerThanThisApp: Error, Sendable, Hashable {}

    private let db: StoreDatabase
    private let files: BlobFiles
    private let copies: HubCopies
    private let gate: any StoreGate
    private let deviceID: () -> String?
    private let wrote: () -> Void
    private let queue: InkQueue
    /// What the user picked on each page, as it was then: once it is written on it is the one written last, and this is
    /// none of the page's layers any more.
    private let picks = Picks()

    private final class Picks: @unchecked Sendable {
        private let lock = NSLock()
        private var layers: [InkPage: Layer] = [:]

        subscript(page: InkPage) -> Layer? {
            get { lock.withLock { layers[page] } }
            set { lock.withLock { layers[page] = newValue } }
        }
    }

    /// gate: what holds the store between passes; deviceID: the Device this one is paired as.
    public init(
        db: StoreDatabase, files: BlobFiles, copies: HubCopies, gate: any StoreGate = Ungated(),
        deviceID: @escaping () -> String?, wrote: @escaping () -> Void = {}
    ) {
        self.db = db
        self.files = files
        self.copies = copies
        self.gate = gate
        self.deviceID = deviceID
        self.wrote = wrote
        queue = InkQueue(db: db, files: files, copies: copies)
    }

    // MARK: what a page shows

    /// A PDF as long as a page shows it: until every one of these is gone, no cleanup takes the PDF.
    public final class OpenPDF: Sendable {
        private let target: String
        private let written: WrittenInk
        private let copies: HubCopies

        fileprivate init(_ target: String, _ written: WrittenInk, _ copies: HubCopies) {
            (self.target, self.written, self.copies) = (target, written, copies)
            written.opened(target)
            copies.opened(target)
        }

        deinit {
            copies.closed(target)
            written.closed(target)
        }
    }

    /// Holds the PDF sha256 for a page that is about to show it. A file that is gone already is to be fetched again.
    public func open(_ sha256: String) -> OpenPDF {
        OpenPDF(sha256, files.written, copies)
    }

    /// A page written on, from before its canvas is read until that one can hand nothing over any more and all of it is on
    /// the disk (InkDesk.Turn). Until then the canvas may hold refused strokes, so they are not saved again (saveAgain), and
    /// the PDF stays.
    public final class Writing: Sendable {
        private let page: InkPage
        private let written: WrittenInk
        private let pdf: OpenPDF
        private let moves: Int

        fileprivate init(_ page: InkPage, _ written: WrittenInk, _ pdf: OpenPDF) {
            (self.page, self.written, self.pdf) = (page, written, pdf)
            moves = written.began(page)
        }

        fileprivate var isOfHubLeft: Bool { written.isOfHubLeft(moves) }

        deinit { written.ended(page) }
    }

    public func write(on page: InkPage) -> Writing {
        Writing(page, files.written, open(page.target))
    }

    /// "내려받은 자료 지우기": every copy fetched from the Hub goes, the kept ones too, but those of the PDFs written on or
    /// open now. It waits for no pass, but for what is being written or cleaned up: not to be called on the main thread.
    public func clearCopies() {
        HeldPDFs(db: db, files: files, copies: copies).clear()
    }

    public func shown(on page: InkPage) throws -> Shown {
        try files.written.locked { try shown(on: page, written: files.written.entries().map(\.note)) }
    }

    private func shown(on page: InkPage, written: [WrittenInk.Note]) throws -> Shown {
        let device = deviceID()
        return try db.snapshot { store in
            let shown = try store.shownInk(on: page, device: device, written: written, picked: picks[page])
            return Shown(
                layers: shown.layers, canvas: shown.canvas, own: shown.own,
                refused: try shown.refused.map { try withFiles($0, store, written) }, isAhead: shown.isAhead
            )
        }
    }

    /// What page draws, with what this device wrote as it is here now. open is the canvas open on it (InkDesk.openCanvas).
    public func ink(on page: InkPage, open: OpenCanvas? = nil) throws -> PageInk {
        try files.written.locked {
            let written = try files.written.entries().map(\.note)
            return try db.snapshot { store in
                let shown = try store.shownInk(on: page, device: deviceID(), written: written, picked: picks[page])
                return try store.pageInk(of: shown, on: page, open: open) { file($0) }
            }
        }
    }

    /// What the user can do about the handwriting of page, as it is here now.
    public func matters(on page: InkPage) throws -> InkMatters {
        try files.written.locked {
            let written = try files.written.entries().map(\.note)
            return try db.snapshot { store in
                try store.matters(of: store.shownInk(on: page, device: deviceID(), written: written, picked: picks[page])) { file($0) }
            }
        }
    }

    /// What a canvas on page starts from. The files of this device's own layer that are gone from here, as once their save
    /// was kept its time, are fetched with open, which is MaterialFiles.open. Waits for what it fetches.
    public func start(on page: InkPage, open: (_ sha256: String) throws -> MaterialFiles.Opened) throws -> InkStart {
        let shown = try shown(on: page)
        guard let canvas = shown.canvas, let layer = shown.layers.first(where: { $0.id == shown.own }) else {
            return .ready(nil, drawing: nil)
        }
        if let strokes = data(layer.strokes), let drawing = data(layer.drawing) {
            return Strokes.isWhollyKnown(strokes) ? .ready(canvas, drawing: drawing) : .newer
        }
        var fetched: [URL] = []
        for sha256 in [layer.drawing, layer.strokes] {
            switch try open(sha256) {
            case .ready(let file): fetched.append(file)
            case .unavailable(let reason): return .unavailable(reason)
            case .large, .progress: return .unavailable(.offline)
            }
        }
        do {
            let drawing = try Data(contentsOf: fetched[0])
            return .ready(try goOn(in: layer, drawing: fetched[0], strokes: fetched[1]), drawing: drawing)
        } catch is NewerThanThisApp {
            return .newer
        }
    }

    /// The bytes of a layer's file, whose place may change as it is queued.
    private func data(_ sha256: String) -> Data? {
        files.written.locked { file(sha256).flatMap { try? Data(contentsOf: $0) } }
    }

    /// The file of a layer's drawing or strokes; nil when it has to be fetched first. It is to be read at once: the file of
    /// what was just written moves when it is queued, so one that is gone is asked for again.
    public func file(_ sha256: String) -> URL? {
        files.written.locked {
            files.has(sha256) ? files.file(sha256) : files.written.file(sha256) ?? copies.copy(sha256)
        }
    }

    /// The next canvas on the page goes on in layer, one of this device's own, as long as the app runs: nothing is written or
    /// sent. A canvas that has not handed over all goes on where it was. False when the page does not show the layer as the
    /// user saw it any more.
    public func pick(_ layer: Layer) throws -> Bool {
        guard try shown(on: layer.page).layers.contains(where: { $0.id == layer.id && $0.isOwn && $0.strokes == layer.strokes })
        else { return false }
        picks[layer.page] = layer
        return true
    }

    // MARK: writing

    /// Keeps what the canvas holds and queues it. canvas is where it went on, as shown gave it or the save before; nil for
    /// the first handwriting of this device on the page. Returns where it goes on now; nil when nothing was written yet.
    /// It is on the disk before this returns, and goes to the Hub from there wherever the app is killed after. sends: false
    /// leaves asking for a pass to send(), as while the user still writes. writing: what the canvas had of the page since it
    /// began; when the user moved to another Hub since, what it holds is told of with the refused (#178 decision 10).
    @discardableResult
    public func save(
        _ strokes: Strokes, drawing: Data, on page: InkPage, from canvas: Canvas?, by writing: Writing? = nil, sends: Bool = true
    ) throws -> Canvas? {
        let copy = try files.copyIn(InputStream(data: try strokes.written()))
        defer { files.discard(copy) }
        if canvas == nil && !strokes.strokes.contains(where: { !$0.points.isEmpty }) { return nil }
        if copy.kept.sha256 == canvas?.strokes { return canvas }
        let drawn = try files.copyIn(InputStream(data: drawing))
        defer { files.discard(drawn) }
        let layer = LayerRevision(
            id: canvas?.layerID ?? newID(), targetBlobSHA256: page.target, pageNumber: page.number,
            drawingBlob: drawn.kept.sha256, strokesBlob: copy.kept.sha256
        )
        let save = SaveLayer(mutationID: newID(), layer: layer, baseStrokes: canvas?.strokes)
        try files.written.locked {
            try keep(note(save, [copy, drawn], isOfHubLeft: writing?.isOfHubLeft == true), [copy, drawn])
        }
        return queued(save, as: save.mutationID, sends: sends)
    }

    /// Has what was saved without sending sent.
    public func send() {
        wrote()
    }

    /// Goes on in another Device's layer: the Hub copies it to a new one of this Device's, and the original is drawn no
    /// more. drawing and strokes are its files, fetched for this. The copy is kept as the user saw it too, beside the
    /// adopt: a restored Hub may hold only an older look of the original (HARNESS "앱이 지킬 것"). It is on the disk before
    /// this returns, as a save is. A layer that changed since the user saw it is not adopted.
    func adopt(_ source: Layer, drawing: URL, strokes: URL) throws -> Adopted {
        guard Strokes.isWhollyKnown(try Data(contentsOf: strokes)) else { throw NewerThanThisApp() }
        let copy = try copyIn(source, drawing: drawing, strokes: strokes)
        defer { copy.forEach(files.discard) }
        let seen = asSeen(source, id: newID())
        let adopt = AdoptLayer(mutationID: newID(), sourceID: source.id, id: seen.layer.id)
        let refusal = try files.written.locked { () -> Adopted? in
            if files.written.isWritten(on: source.page) { return .isWrittenOn }
            let written = try files.written.entries().map(\.note)
            let device = deviceID()
            // The epoch of the very page the look is taken from: a pass may learn of a restore at any moment.
            let (isShown, epoch) = try db.snapshot { store in
                (try store.shownInk(on: source.page, device: device, written: written).layers.contains(source), try store.meta()?.epoch)
            }
            guard isShown, !source.isOwn else { return .changed }
            try keep(note(seen, copy, adopt: adopt, epoch: epoch), copy)
            picks[source.page] = nil
            return nil
        }
        return refusal ?? .done(queued(seen, as: adopt.mutationID))
    }

    /// The same, with its files fetched by open, which is MaterialFiles.open. Waits for what it fetches; hasLeft says whether
    /// the user is still there once it came.
    public func adopt(_ source: Layer, hasLeft: () -> Bool, open: (_ sha256: String) throws -> MaterialFiles.Opened) throws -> Adopted {
        if files.written.isWritten(on: source.page) { return .isWrittenOn }
        var fetched: [URL] = []
        for sha256 in [source.drawing, source.strokes] {
            switch try open(sha256) {
            case .ready(let file): fetched.append(file)
            case .unavailable(let reason): return hasLeft() ? .left : .unavailable(reason)
            case .large, .progress: return hasLeft() ? .left : .unavailable(.offline)
            }
        }
        if hasLeft() { return .left }
        do {
            return try adopt(source, drawing: fetched[0], strokes: fetched[1])
        } catch is NewerThanThisApp {
            return .newer
        }
    }

    private func note(
        _ save: SaveLayer, _ copies: [BlobFiles.Copy], adopt: AdoptLayer? = nil, epoch: String? = nil, isOfHubLeft: Bool = false
    ) -> WrittenInk.Note {
        let sizes = Dictionary(copies.map { ($0.kept.sha256, $0.kept.size) }, uniquingKeysWith: { first, _ in first })
        return WrittenInk.Note(save: save, adopt: adopt, sizes: sizes, deviceID: deviceID(), epoch: epoch, isOfHubLeft: isOfHubLeft)
    }

    /// The PDF is held first, as nothing fetches it again for this. That it cannot be is no reason to lose the strokes:
    /// InkQueue holds it too.
    private func keep(_ note: WrittenInk.Note, _ copied: [BlobFiles.Copy]) throws {
        try? copies.hold(note.page.target)
        try files.written.write(note, copied)
    }

    /// Queues what is written when nothing holds the store now, and has it sent. A failure to queue it leaves it where it is
    /// for the next hold. Returns where the canvas goes on; id is the mutation_id of the note.
    private func queued(_ save: SaveLayer, as id: String, sends: Bool = true) -> Canvas {
        let written = Canvas(layerID: save.layer.id, strokes: save.layer.strokesBlob)
        let canvases = try? gate.ifBetweenPasses { try queue.take() }
        if sends { wrote() }
        return canvases?[id] ?? written
    }

    /// Keeps the files of a layer of this Device's that were fetched to go on in it, as the copy an adopt made on the Hub
    /// from strokes this device had not seen. Such a copy is from now on the one the user saw.
    public func goOn(in layer: Layer, drawing: URL, strokes: URL) throws -> Canvas {
        guard Strokes.isWhollyKnown(try Data(contentsOf: strokes)) else { throw NewerThanThisApp() }
        let copy = try copyIn(layer, drawing: drawing, strokes: strokes)
        defer { copy.forEach(files.discard) }
        try gate.betweenPasses {
            try queue.take()
            try files.place(copy)
            try db.inTransaction {
                let rows = try db.inkRows(of: layer.id)
                guard let adopt = rows.first(where: { $0.op == layerAdopt && $0.isIn(keptAsSentStates) }),
                      !rows.contains(where: { $0.savedLayer?.layer.strokesBlob == layer.strokes })
                else { return }
                try nameBlobs(of: copy.map(\.kept), state: .stored)
                for row in rows where row.savedLayer?.isCopyAsSeen == true && row.result == nil && row.isIn([.settled]) {
                    try db.removeOutbox(seq: row.seq)
                }
                let seen = asSeen(layer, id: layer.id)
                try db.enqueue(.saveLayer(seen), state: .settled)
                if let answered = adopt.answeredAtMs, let row = try db.outbox(mutationID: seen.mutationID) {
                    try db.setAnswered(seq: row.seq, at: answered)
                }
            }
        }
        return Canvas(layerID: layer.id, strokes: layer.strokes)
    }

    /// The user's choice between a sibling and the layer it was written beside, both as the page showed them. Nothing is
    /// queued when either changed since, and the Hub, which may know of more, changes nothing then: the user is asked again.
    /// Nor is it before the Hub knows both, as a choice names them by their strokes.
    /// seen: the strokes of the layers that were drawn before the user, as one is not given up for another unseen.
    public func resolve(_ sibling: Layer, _ original: Layer, keep: LayerKept, seen: Set<String>) throws -> Chosen {
        if keep != .both && !seen.isSuperset(of: [sibling.strokes, original.strokes]) { return .unseen }
        let chosen = try gate.betweenPasses {
            try queue.take()
            return try files.written.locked { () -> Chosen in
                if files.written.isWritten(on: sibling.page) { return .isWrittenOn }
                let device = deviceID(), written = try files.written.entries().map(\.note)
                return try db.inTransaction {
                    let shown = try db.shownInk(on: sibling.page, device: device, written: written)
                    if shown.isAhead { return .isAhead }
                    guard shown.conflicts.contains(where: { $0 == (sibling, original) }) else { return .changed }
                    let resolve = ResolveLayer(
                        mutationID: newID(), siblingID: sibling.id, siblingStrokes: sibling.strokes,
                        originalID: original.id, originalStrokes: original.strokes, keep: keep
                    )
                    try db.enqueue(.resolveLayer(resolve), state: .pending, editions: .on(sibling.page))
                    return .done
                }
            }
        }
        if chosen == .done { wrote() }
        return chosen
    }

    // MARK: refused handwriting

    /// Every refused save, the latest answer first. Of saves made one from another only the last is told of: it holds what
    /// the ones before did, but for what the user erased.
    public func refused() throws -> [Refused] {
        try files.written.locked {
            let written = try files.written.entries().map(\.note)
            return try db.snapshot { store in try store.refusedInk(written: written).map { try withFiles($0, store, written) } }
        }
    }

    public enum SavedAgain: Sendable, Hashable {
        /// Where a canvas on it goes on.
        case saved(Canvas)
        /// It is refused no more.
        case gone
        /// Its page is written on now (Writing): the open canvas may hold the same strokes, which would then be in two layers.
        case isWrittenOn
    }

    /// Queues refused handwriting again as a new layer, so the Hub judges it as if never seen.
    @discardableResult
    public func saveAgain(_ seq: Int64) throws -> SavedAgain {
        let saved = try gate.betweenPasses {
            try queue.take()
            return try files.written.locked { try db.inTransaction { () -> SavedAgain in
                guard let row = try db.refusedInkRows().first(where: { $0.seq == seq }), let save = row.savedLayer else { return .gone }
                if files.written.isWritten(on: InkPage(save.layer)) { return .isWrittenOn }
                let blobs = try InkBlobs(save.layer).payload.map { sha256 in
                    guard files.has(sha256) else { throw StoreError.gone("the file \(sha256) of the handwriting is gone") }
                    return BlobFiles.Kept(sha256: sha256, size: files.size(sha256))
                }
                try removeRefused(row)
                try nameBlobs(of: blobs, state: .stored)
                var layer = save.layer
                layer.id = newID()
                try db.enqueue(.saveLayer(SaveLayer(mutationID: newID(), layer: layer, baseStrokes: nil)), state: .held)
                picks[InkPage(layer)] = nil
                try db.settleHeld()
                return .saved(Canvas(layerID: layer.id, strokes: layer.strokesBlob))
            } }
        }
        if case .saved = saved { wrote() }
        return saved
    }

    /// How many pieces of handwriting wait here that cannot be read whole, as on a damaged disk. They cannot be shown, sent or
    /// dropped, and nothing deletes them: the user is told that they are there.
    public func unreadable() throws -> Int {
        try files.written.unreadable()
    }

    /// Drops the refused handwriting asked about for good, with what it was made from and its files. Nothing goes when it is
    /// not refused any more, or not with what was refused then, or when the PDF would go too and the user was not told.
    public func discard(_ asked: Refused) throws -> Discarded {
        try gate.betweenPasses {
            try queue.take()
            var named: Set<String> = []
            let discarded = try db.inTransaction { () -> Discarded in
                guard let row = try db.outbox(seq: asked.seq) else { return .gone }
                guard let now = try db.refusedInk(written: []).first(where: { $0.seq == row.seq }), now.refusalID == asked.refusalID,
                      try asked.takesPDF || !withFiles(now, db, []).takesPDF
                else { return .changed }
                named = try removeRefused(row)
                return .dropped
            }
            queue.drop(named)
            return discarded
        }
    }

    // MARK: rows

    private func asSeen(_ layer: Layer, id: String) -> SaveLayer {
        SaveLayer(
            mutationID: newID(),
            layer: LayerRevision(
                id: id, targetBlobSHA256: layer.page.target, pageNumber: layer.page.number, drawingBlob: layer.drawing,
                strokesBlob: layer.strokes
            ),
            baseStrokes: layer.strokes
        )
    }

    private func nameBlobs(of kept: [BlobFiles.Kept], state: TransferState) throws {
        for blob in kept {
            try db.addBlobIfAbsent(sha256: blob.sha256, size: blob.size, state: state)
        }
    }

    private func withFiles(_ refused: Refused, _ store: StoreDatabase, _ written: [WrittenInk.Note]) throws -> Refused {
        let originals = Originals(files: files, copies: copies)
        let isSavable = [refused.drawing, refused.strokes].allSatisfy(files.has)
        return Refused(
            seq: refused.seq, refusalID: refused.refusalID, page: refused.page, drawing: refused.drawing,
            strokes: refused.strokes, refusal: refused.refusal, answeredAtMs: refused.answeredAtMs,
            lacksFiles: !isSavable || !originals.has(refused.page.target), isSavable: isSavable,
            takesPDF: try takesPDF(refused, store, written)
        )
    }

    /// Whether the PDF is here and is let go with refused: no other handwriting needs it, and neither a Capture made here
    /// holds the original nor a row of the feed the copy.
    private func takesPDF(_ refused: Refused, _ store: StoreDatabase, _ written: [WrittenInk.Note]) throws -> Bool {
        let target = refused.page.target
        guard let row = try store.outbox(seq: refused.seq), !written.contains(where: { $0.page.target == target }),
              try store.isHeld(target, byRefused: [row] + store.refusedInk(behind: row))
        else { return false }
        let original = try files.has(target) && (try? files.keptUnnamed().contains(target)) == false
            && store.keptAttachments(of: target).allSatisfy { $0.standing == .purged }
        return try original || copies.holds(target) && !store.feedNames(target)
    }

    /// Removes the refused save with those it was made from, and returns the Blobs of them all.
    @discardableResult
    private func removeRefused(_ row: OutboxRow) throws -> Set<String> {
        try ([row] + db.refusedInk(behind: row)).reduce(into: []) { blobs, gone in
            try db.removeOutbox(seq: gone.seq)
            if let save = gone.savedLayer { blobs.formUnion(InkBlobs(save.layer).payload) }
        }
    }

    // MARK: files

    private func copyIn(_ layer: Layer, drawing: URL, strokes: URL) throws -> [BlobFiles.Copy] {
        var copied: [BlobFiles.Copy] = []
        do {
            for (file, sha256) in [(drawing, layer.drawing), (strokes, layer.strokes)] {
                guard let source = InputStream(url: file) else { throw StoreError.gone("no file \(file.path)") }
                copied.append(try files.copyIn(source))
                guard copied.last?.kept.sha256 == sha256 else { throw StoreError.refused("\(file.path) is not \(sha256)") }
            }
        } catch {
            copied.forEach(files.discard)
            throw error
        }
        return copied
    }
}
