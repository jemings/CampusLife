import CampusLifeKit
import Combine
import PDFKit
import PencilKit
import UIKit
import Wire

/// The handwriting of the whole app: where every canvas hands what it holds, and the open documents that show it (#17).
@MainActor
final class InkWorks: ObservableObject {
    /// What is only in memory, as a save of it failed, of the pages no window writes on; the list of the documents says so.
    @Published private(set) var unsaved: [UnsavedInk] = []

    let desk: InkDesk<DrawnInk>
    let ink: Handwriting
    let files: MaterialFiles
    /// "확인 필요", whose refused handwriting a page shows too.
    let rejected: RejectedScreen
    private let time: any BackgroundTime
    private let screens = NSHashTable<InkScreen>.weakObjects()
    /// The canvases put away just now, of closed documents too: PencilKit may still finish a stroke on one.
    private var retired: [PageCanvas] = []
    private var answers: AnyCancellable?
    /// How long one is kept for that. Chosen, not measured.
    private static let finishing: TimeInterval = 10

    init(
        ink: Handwriting, files: MaterialFiles, rejected: RejectedScreen, time: any BackgroundTime = SystemBackgroundTime(name: "campuslife.ink"),
        saves: DispatchQueue = DispatchQueue(label: "campuslife.ink", qos: .userInitiated)
    ) {
        self.ink = ink
        self.files = files
        self.rejected = rejected
        self.time = time
        desk = InkDesk(
            save: { drawn, page, canvas, writing in
                try ink.save(
                    PencilInk.strokes(of: drawn.drawing, on: drawn.box), drawing: drawn.drawing.dataRepresentation(), on: page,
                    from: canvas, by: writing as? Handwriting.Writing, sends: false
                )
            },
            send: { ink.send() },
            run: { saves.async(execute: $0) },
            after: { rest, work in saves.asyncAfter(deadline: .now() + rest, execute: work) },
            writing: { ink.write(on: $0) }
        )
        desk.changed = { [weak self] in Task { @MainActor in self?.refresh() } }
        // dropped or saved again, wherever the user did it
        answers = rejected.$entries.map { $0.compactMap(\.ink) }.removeDuplicates().dropFirst().sink { [weak self] _ in
            Task { @MainActor in self?.refresh() }
        }
    }

    /// The handwriting of the PDF target for a window that is about to read it: the PDF stays while the screen lives.
    func screen(_ target: String) -> InkScreen {
        let screen = InkScreen(target: target, works: self)
        screens.add(screen)
        return screen
    }

    /// What the pages show has changed here.
    func refresh() {
        unsaved = desk.troublesLeft()
        screens.allObjects.forEach { $0.reload(again: false) }
    }

    /// As after a pass: what did not come from the Hub before may come now.
    func reload() {
        screens.allObjects.forEach { $0.reload(again: true) }
    }

    func again() { desk.again() }

    func drop(_ unsaved: [UnsavedInk]) {
        desk.drop(unsaved)
    }

    /// A canvas that is off its page: what it holds is handed over now, and once more when no stroke can come any more.
    func retire(_ canvas: PageCanvas) {
        canvas.handOver()
        retired.append(canvas)
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(Self.finishing))
            canvas.handOver()
            self?.retired.removeAll { $0 === canvas }
        }
    }

    /// The app leaves the front: what was written gets to the disk before the system stops the app, and is sent if a pass
    /// may still run.
    func settle() {
        let time = AskedTime(self.time)
        (screens.allObjects.compactMap { $0.canvas } + retired).forEach { $0.handOver() }
        desk.settle { Task { @MainActor in time.end() } }
    }
}

/// The handwriting of one open document in one window: what its pages draw, and the canvas while this window has the pen.
/// It draws what the kit says (InkPages, InkDesk, Handwriting.start) and keeps no rule of its own.
@MainActor
final class InkScreen: NSObject, ObservableObject {
    enum Mode { case reading, writing }

    @Published private(set) var mode = Mode.reading
    /// Whether the canvas of the page is on its way, as when its files are fetched.
    @Published private(set) var isOpening = false
    /// Why this window does not write, or not on this page.
    @Published private(set) var notice: String?
    @Published private(set) var pages: [Int64: InkPages.Page] = [:]
    /// The pages with a layer whose file does not read as a picture.
    @Published private(set) var unreadable: Set<Int64> = []
    @Published private(set) var unsaved: [UnsavedInk] = []
    /// "이 쪽의 필기", while it is open.
    @Published private(set) var matters: MattersScreen?
    /// The page on the screen, from 1.
    @Published private(set) var number: Int64 = 1

    let target: String
    /// The user is at work on the page: the pen came down, or its writing or "이 쪽의 필기" was asked for.
    var worked: () -> Void = {}
    private let works: InkWorks
    private let held: Handwriting.OpenPDF
    private let reading: InkPages
    private let window = UUID()
    private(set) var views: [Int64: PageInkView] = [:]
    private var images: [String: UIImage] = [:]
    private(set) var canvas: PageCanvas?
    /// Of the canvas, also while it waits for its page.
    private var turn: InkDesk<DrawnInk>.Turn?
    private lazy var picker = Self.picker()
    /// Which opening of a canvas is the one waited for.
    private var opening = 0
    /// The page the user chose to write on in "이 쪽의 필기", until writing starts.
    private var goesOn: Int64?
    /// From the opening of the sheet until it is off the screen, also while it closes.
    private var isUnderSheet = false

    init(target: String, works: InkWorks) {
        self.target = target
        self.works = works
        held = works.ink.open(target)
        let (ink, files, desk) = (works.ink, works.files, works.desk)
        reading = InkPages(
            target: target, read: { try ink.ink(on: $0, open: desk.openCanvas(on: $0)) }, file: { ink.file($0) },
            open: { try files.open($0, stopped: $1) }, run: { DispatchQueue.global(qos: .userInitiated).async(execute: $0) }
        )
        super.init()
        unsaved = works.desk.troubles(of: target)
        reading.changed = { [weak self] number, page in Task { @MainActor in await self?.take(page, on: number) } }
    }

    /// The document is off the screen and stays open: what is written is sent, and the pen is free.
    func leave() {
        leaveMatters()
        isUnderSheet = false
        goesOn = nil
        stop()
    }

    /// The document is closed, or its window is: as leave, and nothing more is read.
    func close() {
        leaveMatters()
        putAway()
        mode = .reading
        works.desk.release(window)
        reading.close()
    }

    func reload(again: Bool) {
        unsaved = works.desk.troubles(of: target)
        reading.reload(again: again)
        matters?.reload(again: again)
    }

    // MARK: "이 쪽의 필기"

    /// paper: a picture of the page, to draw its handwriting on.
    func openMatters(on paper: UIImage?) {
        guard matters == nil, let view = views[number] else { return }
        let (page, box) = (InkPage(target: target, number: number), view.space.pageBox)
        worked()
        // As typing ends, or a row is tapped, the focus is on a row of a list. UIKit gives it back to what had it as the sheet
        // came up once the sheet is gone, and the input with it, which the canvas may have by then (#280).
        if canvas?.view.isFirstResponder != true { view.pdf?.takeFreeInput() }
        isUnderSheet = true
        matters = MattersScreen(page: page, box: box, paper: paper, works: works) { [weak self] hasLeft in
            self?.goOn(on: page.number, hasLeft: hasLeft)
        }
    }

    /// The pen goes on in what the user chose on page, once no sheet is over it. A user who left the sheet before that was
    /// done is not made to write, but one who writes would go on in the handwriting they chose to leave. A stroke being
    /// drawn is not cut off: the choice counts from the next canvas on.
    private func goOn(on page: Int64, hasLeft: Bool) {
        if !hasLeft { leaveMatters() }
        if page != number || canvas?.isDrawing == true || (hasLeft && mode == .reading) { return }
        // A canvas opened, or on its way, was read before the choice.
        putAway()
        goesOn = page
        if !isUnderSheet { mattersGone() }
    }

    func leaveMatters() {
        matters?.close()
        matters = nil
    }

    /// The sheet is off the screen. Writing starts only now: of a canvas opened as the sheet closed, PDFKit's text once had
    /// the input, and a canvas without the input shows no tools (#280). One open since before the sheet takes it again.
    func mattersGone() {
        guard matters == nil else { return }
        isUnderSheet = false
        if goesOn == number {
            if mode == .writing { start() } else { write() }
        } else {
            canvas?.view.becomeFirstResponder()
        }
        goesOn = nil
    }

    func again() {
        works.again()
    }

    // MARK: writing

    /// Decision 8: the eraser takes whole strokes, as the Hub's layers hold nothing less.
    static func picker() -> PKToolPicker {
        let picker = PKToolPicker(toolItems: [
            PKToolPickerInkingItem(type: .pen), PKToolPickerInkingItem(type: .pencil), 
            PKToolPickerInkingItem(type: .marker, color: UIColor(red: 1, green: 0.8, blue: 0, alpha: 1)),
            PKToolPickerEraserItem(type: .vector),
        ])
        picker.colorUserInterfaceStyle = .light
        return picker
    }

    func write() {
        guard mode == .reading else { return }
        guard works.desk.take(window, putDown: { [weak self] in
            MainActor.assumeIsolated { self?.putDown() ?? true }
        }) else {
            notice = "다른 창에서 쓰고 있습니다. 그 창에서 펜을 뗀 뒤 다시 누르세요."
            return
        }
        mode = .writing
        worked()
        start()
    }

    func stop() {
        guard mode == .writing else { return }
        putAway()
        mode = .reading
        notice = nil
        works.desk.release(window)
    }

    /// Another window takes the pen; not in the middle of a stroke.
    private func putDown() -> Bool {
        if canvas?.isDrawing == true { return false }
        putAway()
        mode = .reading
        notice = "다른 창에서 필기합니다. 이 창에서는 볼 수만 있습니다."
        return true
    }

    func turned(to index: Int) {
        let turned = Int64(index) + 1
        guard turned != number else { return }
        number = turned
        guard mode == .writing else { return }
        putAway()
        start()
    }

    private func putAway() {
        opening += 1
        isOpening = false
        goesOn = nil
        waiting = nil
        let (canvas, turn) = (self.canvas, self.turn)
        (self.canvas, self.turn) = (nil, nil)
        if let canvas { works.retire(canvas) }
        if let turn { works.desk.putAway(turn) }
        guard let canvas else { return }
        picker.setVisible(false, forFirstResponder: canvas.view)
        picker.removeObserver(canvas.view)
        // An undo of a page that is gone would change it unseen.
        canvas.view.undoManager?.removeAllActions()
        canvas.view.resignFirstResponder()
        if let view = views[canvas.page.number], view.canvas === canvas.view {
            view.hold(PencilInk.image(of: canvas.view.drawing, on: view.space.pageBox))
            view.putAway()
        }
        reading.reload()
    }

    private func start() {
        notice = nil
        goesOn = nil
        let page = InkPage(target: target, number: number)
        if unwritable.contains(number) {
            notice = Self.noPlace
            return
        }
        let begun: InkDesk<DrawnInk>.Reading
        switch works.desk.start(on: page) {
        case .unsaved(let unsaved, let turn): return place(unsaved.drawing, on: page, turn)
        case .read(let reading): begun = reading
        }
        opening += 1
        isOpening = true
        let (mine, ink, files) = (opening, works.ink, works.files)
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let started = Result { try ink.start(on: page) { try files.open($0, large: true) } }
            Task { @MainActor in self?.started(started, begun, on: page, mine) }
        }
    }

    private func started(
        _ started: Result<InkStart, any Error>, _ begun: InkDesk<DrawnInk>.Reading, on page: InkPage, _ mine: Int
    ) {
        guard mine == opening, mode == .writing else { return }
        isOpening = false
        switch started {
        case .success(.ready(let from, drawing: let data)):
            do {
                let drawing = try data.map { try PKDrawing(data: $0) } ?? PKDrawing()
                guard let turn = works.desk.open(begun, from: from) else { return start() }
                place(drawing, on: page, turn)
            } catch {
                notice = "이 앱이 이 쪽의 필기를 이어 쓸 수 없습니다. 볼 수만 있습니다."
            }
        case .success(.newer):
            notice = "더 새 버전의 앱으로 쓴 필기입니다. 앱을 업데이트하면 이어 쓸 수 있고, 지금은 볼 수만 있습니다."
        case .success(.unavailable(let reason)):
            notice = "이 쪽의 필기를 Hub에서 받지 못해 이어 쓸 수 없습니다. \(MaterialViewer.why(reason))"
        case .failure(let error):
            notice = "이 쪽의 필기를 읽지 못해 이어 쓸 수 없습니다. \(error)"
        }
    }

    /// Puts a canvas with drawing on page, once PDFKit shows the page.
    private func place(_ drawing: PKDrawing, on page: InkPage, _ turn: InkDesk<DrawnInk>.Turn) {
        self.turn = turn
        guard let view = views[page.number] else {
            waiting = (drawing, page, turn)
            return
        }
        let desk = works.desk
        let canvas = PageCanvas(page: page, box: view.space.pageBox, drawing: drawing) { desk.keep($0, by: turn) }
        canvas.began = { [weak self] in self?.worked() }
        self.canvas = canvas
        view.write(with: canvas.view)
        picker.addObserver(canvas.view)
        picker.setVisible(true, forFirstResponder: canvas.view)
        canvas.view.becomeFirstResponder()
    }

    private static let noPlace = "이 쪽은 크기가 올바르지 않아 필기할 수 없습니다."
    /// The pages whose box is empty.
    private var unwritable: Set<Int64> = []
    /// The canvas to put on a page PDFKit has not shown yet.
    private var waiting: (drawing: PKDrawing, page: InkPage, turn: InkDesk<DrawnInk>.Turn)?

    // MARK: what the pages draw

    private func take(_ page: InkPages.Page, on number: Int64) async {
        pages[number] = page
        guard let box = views[number]?.space.pageBox else { return }
        // The canvas draws this device's own while it is open.
        let wanted = page.layers.filter { images[$0.sha256] == nil && !(canvas?.page.number == number && $0.id == page.own) }
        let made = await Task.detached { () -> [String: UIImage] in
            wanted.reduce(into: [:]) { made, layer in
                switch layer.file {
                case .drawing(let file):
                    made[layer.sha256] = (try? PKDrawing(data: Data(contentsOf: file))).map { PencilInk.image(of: $0, on: box) }
                case .overlay(let file):
                    made[layer.sha256] = PencilInk.image(ofOverlay: file, on: box)
                }
            }
        }.value
        guard pages[number] == page, let view = views[number] else { return }
        images.merge(made) { _, new in new }
        view.show(page.layers.map { (id: $0.id, image: images[$0.sha256]) }, own: page.own)
        if wanted.contains(where: { made[$0.sha256] == nil }) { unreadable.insert(number) } else { unreadable.remove(number) }
        if works.desk.unsaved(on: InkPage(target: target, number: number)) == nil { view.hold(nil) }
        let used = Set(pages.values.flatMap(\.layers).map(\.sha256))
        images = images.filter { used.contains($0.key) }
    }

    private func appear(_ page: PDFPage, in pdf: PDFView) -> UIView? {
        guard let index = pdf.document?.index(for: page), index != NSNotFound else { return nil }
        let number = Int64(index) + 1
        guard let view = PageInkView(page: page, number: number, in: pdf) else {
            unwritable.insert(number)
            if mode == .writing && number == self.number { Task { notice = Self.noPlace } }
            return nil
        }
        views[number] = view
        let at = InkPage(target: target, number: number)
        if let unsaved = works.desk.unsaved(on: at) { view.hold(PencilInk.image(of: unsaved.drawing, on: unsaved.box)) }
        reading.appear(number)
        if let canvas, canvas.page == at {
            view.write(with: canvas.view)
        } else if let waiting, waiting.page == at, mode == .writing {
            self.waiting = nil
            place(waiting.drawing, on: at, waiting.turn)
        }
        return view
    }

    /// pdf is off the screen for good, and PDFKit does not tell of its pages. Not told of within the update that takes it off.
    func gone(_ pdf: PDFView) {
        Task {
            // A PDFView that still has its provider was at times kept by PDFKit after it went (6 of 48 on the simulator).
            pdf.pageOverlayViewProvider = nil
            for view in views.values where view.pdf === pdf { disappear(view) }
        }
    }

    private func disappear(_ view: UIView) {
        guard let view = view as? PageInkView, views[view.number] === view else { return }
        views[view.number] = nil
        pages[view.number] = nil
        reading.disappear(view.number)
    }
}

extension InkScreen: @preconcurrency PDFPageOverlayViewProvider {
    func pdfView(_ view: PDFView, overlayViewFor page: PDFPage) -> UIView? { appear(page, in: view) }

    func pdfView(_ pdfView: PDFView, willDisplayOverlayView overlayView: UIView, for page: PDFPage) { overlayView.setNeedsLayout() }

    func pdfView(_ pdfView: PDFView, willEndDisplayingOverlayView overlayView: UIView, for page: PDFPage) { disappear(overlayView) }
}
