import CampusLifeKit
import Combine
import Foundation
import PDFKit
import PencilKit
import SwiftUI
import Testing
import UIKit
import Wire

@testable import CampusLife

/// What only the app shows of handwriting (#17 PR6): PencilKit's strokes as strokes.v1, where PDFKit shows a page, and the
/// canvas that goes from page to page and window to window. The rules are the kit's, tested there.
@MainActor
@Suite(.serialized)
final class InkAppTests {
    let root: URL
    let db: StoreDatabase
    let files: BlobFiles
    let ink: Handwriting
    let works: InkWorks
    let sync: SyncStore
    let rejected: RejectedScreen
    let time = AgendaAppTests.CheckTime()
    let pdf: Data
    let target: String

    init() throws {
        root = FileManager.default.temporaryDirectory.appending(path: "ink-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let files = BlobFiles(directory: root.appending(path: "blobs", directoryHint: .isDirectory))
        self.files = files
        let copies = HubCopies(directory: root.appending(path: "copies", directoryHint: .isDirectory), now: { 0 })
        let db = try StoreDatabase(path: root.appending(path: "store.db").path)
        self.db = db
        ink = Handwriting(db: db, files: files, copies: copies, deviceID: { Self.device })
        sync = SyncStore(db: db, files: files, copies: copies, deviceID: { Self.device }, now: { Instant.current() })
        try sync.knowHub(hubID: UITestHub.hubID, epoch: UITestHub.epoch)
        rejected = RejectedScreen(
            rejected: Rejected(db: db, ink: ink), work: StoreWork(gate: Ungated(), run: { $0() }), announcer: Announcer(post: { _ in })
        )
        works = InkWorks(
            ink: ink, files: MaterialFiles(originals: files, copies: copies, hub: { nil }, metered: { false }), rejected: rejected, time: time
        )
        pdf = UITestHub.pages(3)
        target = try files.put(InputStream(data: pdf)).sha256
    }

    nonisolated static let device = "5b0d6d0e-2f4c-4a6e-9c5a-0a1b2c3d4e01"

    deinit { try? FileManager.default.removeItem(at: root) }

    // MARK: strokes

    static func stroke(
        _ places: [CGPoint], ink: PKInk = PKInk(.pen, color: .black), width: CGFloat = 4, transform: CGAffineTransform = .identity,
        mask: UIBezierPath? = nil
    ) -> PKStroke {
        let points = places.enumerated().map { index, place in
            PKStrokePoint(
                location: place, timeOffset: Double(index) / 60, size: CGSize(width: width, height: width), opacity: 1, force: 1,
                azimuth: 0, altitude: .pi / 2
            )
        }
        return PKStroke(ink: ink, path: PKStrokePath(controlPoints: points, creationDate: Date(timeIntervalSince1970: 0)), transform: transform, mask: mask)
    }

    static let box = PageBox(w: 600, h: 800, rotation: 0)
    static let bend = [CGPoint(x: 60, y: 80), CGPoint(x: 120, y: 80), CGPoint(x: 240, y: 400), CGPoint(x: 300, y: 80), CGPoint(x: 360, y: 80)]

    /// A control point is not on the curve; every point written is.
    @Test func thePointsWrittenLieOnTheCurveAndCloseTogether() throws {
        let stroke = Self.stroke(Self.bend)
        let written = try #require(PencilInk.strokes(of: PKDrawing(strokes: [stroke]), on: Self.box).strokes.first)
        let places = written.points.map { CGPoint(x: $0.x * 600, y: $0.y * 800) }

        let lowest = try #require(places.map(\.y).max())
        #expect(lowest < 380, "the control point at 400 pulls the curve and is not on it")
        let curve = stride(from: 0, through: CGFloat(stroke.path.count - 1), by: 0.005).map { stroke.path.interpolatedLocation(at: $0) }
        for place in places {
            let off = curve.map { hypot($0.x - place.x, $0.y - place.y) }.min() ?? .infinity
            #expect(off < 1, "\(place) is \(off) off the curve")
        }
        for (one, next) in zip(places, places.dropFirst()) { #expect(hypot(one.x - next.x, one.y - next.y) < 4) }
        let end = stroke.path.interpolatedLocation(at: CGFloat(stroke.path.count - 1))
        #expect(places.last.map { hypot($0.x - end.x, $0.y - end.y) < 0.01 } == true, "the end is drawn")
    }

    @Test func aStrokeIsWrittenWithItsColorInkWidthAndTransform() throws {
        let marker = PKInk(.marker, color: UIColor(red: 1, green: 0.8, blue: 0, alpha: 0.5))
        let moved = CGAffineTransform(translationX: 60, y: 0).scaledBy(x: 2, y: 2)
        let written = PencilInk.strokes(
            of: PKDrawing(strokes: [Self.stroke([CGPoint(x: 30, y: 40)], ink: marker, transform: moved)]), on: Self.box
        )

        let stroke = try #require(written.strokes.first)
        #expect(stroke.ink == .marker && stroke.color == "#ffcc0080" && abs(stroke.width - 8) < 0.01)
        #expect(stroke.points.allSatisfy { abs($0.x - 0.2) < 0.001 && abs($0.y - 0.1) < 0.001 } && !stroke.points.isEmpty)
        #expect(written.pageBox == Self.box)
    }

    /// What a mask left of a stroke is written, and not what it hides.
    @Test func aStrokeCutByAMaskIsWrittenAsWhatIsLeft() {
        let line = (0...20).map { CGPoint(x: 100 + CGFloat($0) * 10, y: 200) }
        let mask = UIBezierPath(rect: CGRect(x: 0, y: 0, width: 150, height: 800))
        mask.append(UIBezierPath(rect: CGRect(x: 250, y: 0, width: 350, height: 800)))
        let written = PencilInk.strokes(of: PKDrawing(strokes: [Self.stroke(line, mask: mask)]), on: Self.box)

        #expect(written.strokes.count == 2)
        #expect(written.strokes.flatMap(\.points).allSatisfy { !(160...240).contains($0.x * 600) })
    }

    /// How PencilKit shows its marker, against what is written of it for the Hub to draw.
    @Test func theMarkerIsWrittenAsTranslucentAsPencilKitShowsIt() throws {
        let picker = InkScreen.picker()
        let item = try #require(picker.toolItems.compactMap { $0 as? PKToolPickerInkingItem }.first { $0.inkingTool.inkType == .marker })
        let line = (0...20).map { CGPoint(x: 100 + CGFloat($0) * 10, y: 200) }
        let drawing = PKDrawing(strokes: [Self.stroke(line, ink: item.inkingTool.ink, width: 20)])

        let shown = try Self.pixel(PencilInk.image(of: drawing, on: Self.box), at: PageSpace.Point(x: 200 / 600, y: 200 / 800))
        let written = try #require(PencilInk.strokes(of: drawing, on: Self.box).strokes.first)
        let alpha = Double(Int(written.color.suffix(2), radix: 16) ?? 0) / 255 * (written.points[written.points.count / 2].opacity ?? 1)

        #expect(abs(alpha - shown[3]) < 0.1, "shown \(shown), written \(written.color) \(alpha)")
    }

    // MARK: pictures

    /// Red, green, blue and alpha from 0 to 1 at a place of image, from 0 to 1 from the top left.
    static func pixel(_ image: UIImage, at place: PageSpace.Point) throws -> [Double] {
        let picture = try #require(image.cgImage)
        var bytes = [UInt8](repeating: 0, count: 4)
        let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))
        try bytes.withUnsafeMutableBytes { buffer in
            let context = try #require(CGContext(
                data: buffer.baseAddress, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: space,
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ))
            let (width, height) = (CGFloat(picture.width), CGFloat(picture.height))
            context.draw(picture, in: CGRect(x: -place.x * width, y: -(1 - place.y) * height, width: width, height: height))
        }
        return bytes.map { Double($0) / 255 }
    }

    /// A page of 200 by 100 pt with a red mark in its top left quarter.
    private func markedPage(_ size: CGSize = CGSize(width: 200, height: 100)) throws -> URL {
        let data = UIGraphicsPDFRenderer(bounds: CGRect(origin: .zero, size: size)).pdfData { context in
            context.beginPage()
            UIColor.red.setFill()
            context.fill(CGRect(x: 0, y: 0, width: size.width / 2, height: size.height / 2))
        }
        let file = root.appending(path: "\(UUID().uuidString).pdf")
        try data.write(to: file)
        return file
    }

    @Test func theHubsOverlayIsStretchedToThePageUprightAndClear() throws {
        let image = try #require(PencilInk.image(ofOverlay: markedPage(), on: Self.box))

        #expect(image.size == CGSize(width: 600, height: 800))
        let inside = try Self.pixel(image, at: PageSpace.Point(x: 0.25, y: 0.25))
        #expect(inside[0] > 0.9 && inside[3] > 0.9)
        for place in [PageSpace.Point(x: 0.75, y: 0.25), PageSpace.Point(x: 0.25, y: 0.75)] {
            #expect(try Self.pixel(image, at: place)[3] < 0.1, "the page shows through")
        }
        #expect(try PencilInk.image(ofOverlay: files.file(files.put(InputStream(data: Data("no pdf".utf8))).sha256), on: Self.box) == nil)
    }

    // MARK: where a page is

    /// The page in the four turns, with a CropBox inside its MediaBox.
    private func turned(_ rotation: Int, overlay: Provider? = nil) throws -> (PDFView, PDFPage) {
        let document = try #require(PDFDocument(url: markedPage(CGSize(width: 400, height: 600))))
        let page = try #require(document.page(at: 0))
        page.setBounds(CGRect(x: 50, y: 100, width: 300, height: 400), for: .cropBox)
        page.rotation = rotation
        return (PDFPane.view(document: document, page: 0, overlay: overlay), page)
    }

    /// PageSpace, which the Hub's PDFium was checked against, says where PDFKit draws: the corner of the mark, at the point
    /// (200, 300) of the page, is where red ends in PDFKit's own picture.
    @Test(arguments: [0, 90, 180, 270]) func pdfKitShowsAPageAsThePageSpaceSays(rotation: Int) throws {
        let (_, page) = try turned(rotation)
        let space = try #require(PageInkView.space(of: page))
        let size = CGSize(width: space.pageBox.w, height: space.pageBox.h)
        #expect(size == (rotation % 180 == 0 ? CGSize(width: 300, height: 400) : CGSize(width: 400, height: 300)))
        let picture = page.thumbnail(of: size, for: .cropBox)

        for (x, y, isRed) in [(180.0, 320.0, true), (220, 320, false), (180, 280, false), (60, 490, true), (340, 490, false)] {
            let pixel = try Self.pixel(picture, at: space.displayed(PageSpace.Point(x: x, y: y)))
            #expect((pixel[1] < 0.5) == isRed, "\(x), \(y) at \(space.displayed(PageSpace.Point(x: x, y: y))) is \(pixel)")
        }
    }

    /// The canvas and the pictures lie where PDFKit shows the page, whatever its turn.
    @Test(arguments: [0, 90, 180, 270]) func handwritingLiesWherePDFKitShowsThePage(rotation: Int) async throws {
        let provider = Provider()
        let (view, page) = try turned(rotation, overlay: provider)
        let (window, _) = try show(view)
        defer { window.isHidden = true }
        #expect(try await eventually {
            view.layoutIfNeeded()
            return provider.shown?.window != nil
        }, "PDFKit asked for no overlay")
        let overlay = try #require(provider.shown)
        overlay.setNeedsLayout()
        overlay.layoutIfNeeded()

        let space = overlay.space
        for place in [PageSpace.Point(x: 0, y: 0), PageSpace.Point(x: 0.3, y: 0.7), PageSpace.Point(x: 1, y: 1)] {
            let user = space.userSpace(place)
            let expected = view.convert(CGPoint(x: user.x, y: user.y), from: page)
            let drawn = overlay.content.convert(CGPoint(x: place.x * space.pageBox.w, y: place.y * space.pageBox.h), to: view)
            #expect(hypot(expected.x - drawn.x, expected.y - drawn.y) < 1, "\(place): \(drawn), not \(expected)")
        }
    }

    @MainActor final class Provider: NSObject, @preconcurrency PDFPageOverlayViewProvider {
        var shown: PageInkView?

        func pdfView(_ view: PDFView, overlayViewFor page: PDFPage) -> UIView? {
            shown = PageInkView(page: page, number: 1, in: view)
            return shown
        }
    }

    // MARK: the canvas

    /// Decision 8.
    @Test func theEraserOfTheToolsTakesWholeStrokes() {
        let erasers = InkScreen.picker().toolItems.compactMap { $0 as? PKToolPickerEraserItem }
        #expect(erasers.map { $0.eraserTool.eraserType } == [.vector])
    }

    private func show(_ view: UIView) throws -> (UIWindow, UIViewController) {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let host = UIViewController()
        window.rootViewController = host
        window.isHidden = false
        view.frame = host.view.bounds
        host.view.addSubview(view)
        return (window, host)
    }

    private func eventually(times: Int = 200, _ check: () -> Bool) async throws -> Bool {
        for _ in 0..<times {
            if check() { return true }
            try await Task.sleep(for: .milliseconds(50))
        }
        return check()
    }

    /// Hands strokes over as a canvas of page does.
    private func keep(_ strokes: [PKStroke], on page: InkPage) throws {
        guard case .read(let reading) = works.desk.start(on: page) else { throw CocoaError(.fileReadUnknown) }
        let turn = try #require(works.desk.open(reading, from: nil))
        works.desk.keep(DrawnInk(drawing: PKDrawing(strokes: strokes), box: Self.box), by: turn)
        works.desk.putAway(turn)
    }

    /// A window with the document open at its first page.
    private func open() throws -> (InkScreen, PDFView, UIWindow) {
        let screen = works.screen(target)
        let document = try #require(PDFDocument(url: files.file(target)))
        let view = PDFPane.view(document: document, page: 0, overlay: screen)
        return (screen, view, try show(view).0)
    }

    /// As PencilKit leaves the canvas once the pen is lifted.
    private func draw(_ strokes: [PKStroke], in canvas: PageCanvas) {
        canvas.view.drawing = PKDrawing(strokes: strokes)
        canvas.canvasViewDrawingDidChange(canvas.view)
    }

    private func page(_ number: Int64) -> InkPage { InkPage(target: target, number: number) }

    private func strokes(on number: Int64) throws -> Int? {
        let shown = try ink.shown(on: page(number))
        guard let layer = shown.layers.first, let file = ink.file(layer.strokes) else { return nil }
        return try WireJSON.decode(Strokes.self, from: Data(contentsOf: file)).strokes.count
    }

    /// Each change of the canvas is on the disk by itself, a page turned is left with what it held, and the page opened
    /// again goes on from it. The PDF stays as it was.
    @Test func whatTheCanvasHoldsIsKeptAtEachChangeAndThePageGoesOnFromIt() async throws {
        let (screen, view, window) = try open()
        defer { window.isHidden = true }
        screen.write()
        #expect(try await eventually { view.layoutIfNeeded(); return screen.canvas != nil })
        let first = try #require(screen.canvas)
        #expect(first.page == page(1))

        draw([Self.stroke(Self.bend)], in: first)
        #expect(try await eventually { (try? strokes(on: 1)) == 1 })
        draw([Self.stroke(Self.bend), Self.stroke([CGPoint(x: 9, y: 9)])], in: first)
        screen.turned(to: 1)
        PDFPane.go(view, to: 1)
        #expect(try await eventually { (try? strokes(on: 1)) == 2 })
        #expect(try await eventually { view.layoutIfNeeded(); return screen.canvas?.page == page(2) })
        #expect(screen.canvas?.view.drawing.strokes.isEmpty == true)

        screen.stop()
        #expect(screen.canvas == nil && screen.mode == .reading)
        #expect(try strokes(on: 2) == nil, "nothing was written there")
        screen.turned(to: 0)
        PDFPane.go(view, to: 0)
        screen.write()
        #expect(try await eventually { view.layoutIfNeeded(); return screen.canvas != nil })
        #expect(screen.canvas?.view.drawing.strokes.count == 2)
        screen.close()
        #expect(try Data(contentsOf: files.file(target)) == pdf)
    }

    /// A place of the drawing lies at the same place of the page: what is drawn there is written there.
    @Test func theCanvasCountsFromTheCornerOfThePage() async throws {
        let (screen, view, window) = try open()
        defer { window.isHidden = true }
        screen.write()
        #expect(try await eventually { view.layoutIfNeeded(); return screen.canvas?.view.window != nil })
        let canvas = try #require(screen.canvas).view
        let content = try #require(canvas.superview)
        for place in [CGPoint.zero, CGPoint(x: 180, y: 160), CGPoint(x: 612, y: 792)] {
            let shown = canvas.convert(CGPoint(x: place.x * canvas.zoomScale, y: place.y * canvas.zoomScale), to: content)
            #expect(hypot(shown.x - place.x, shown.y - place.y) < 0.5, "\(place) is shown at \(shown)")
        }
        screen.close()
    }

    /// Decision 10: the window the pen goes to has the one canvas, with what the other wrote last.
    @Test func thePenGoesFromOneWindowToTheOther() async throws {
        let (one, view, window) = try open()
        let (two, other, second) = try open()
        defer { [window, second].forEach { $0.isHidden = true } }
        one.write()
        #expect(try await eventually { view.layoutIfNeeded(); return one.canvas != nil })
        let canvas = try #require(one.canvas)
        canvas.canvasViewDidBeginUsingTool(canvas.view)
        two.write()
        #expect(two.mode == .reading && two.notice?.contains("다른 창") == true && one.canvas != nil, "a stroke is being drawn")

        canvas.canvasViewDidEndUsingTool(canvas.view)
        draw([Self.stroke(Self.bend)], in: canvas)
        two.write()

        #expect(one.canvas == nil && one.mode == .reading && one.notice?.contains("볼 수만") == true)
        #expect(try await eventually { other.layoutIfNeeded(); return two.canvas != nil })
        #expect(two.canvas?.view.drawing.strokes.count == 1)
        #expect(try await eventually { one.pages[1]?.layers.count == 1 }, "the first window shows what is written")
    }

    /// The time asked of the system as the app leaves the front ends once the page is on the disk.
    @Test func leavingTheFrontWaitsForThePage() async throws {
        try keep([Self.stroke(Self.bend)], on: page(1))
        works.settle()
        #expect(time.steps == ["begin"])
        #expect(try await eventually { time.steps.count == 2 })
        #expect(try strokes(on: 1) == 1)
    }

    /// A save that fails is said, and what it held stays: here the folder it is written to is no folder.
    @Test func whatCouldNotBeSavedIsSaidAndSavedAgain() async throws {
        let waiting = files.directory.appending(path: "written")
        try? FileManager.default.removeItem(at: waiting)
        try Data().write(to: waiting)
        let screen = works.screen(target)
        try keep([Self.stroke(Self.bend)], on: page(1))
        #expect(try await eventually { screen.unsaved.map(\.page) == [page(1)] && works.unsaved.count == 1 })
        #expect(InkWords.of(screen.unsaved)?.contains("1쪽의 필기를 저장하지 못했습니다") == true)

        try FileManager.default.removeItem(at: waiting)
        screen.again()

        #expect(try await eventually { screen.unsaved.isEmpty && works.unsaved.isEmpty })
        #expect(try strokes(on: 1) == 1)
    }

    /// The strokes of each layer of page that is shown, as how many each holds.
    private func layers(on number: Int64) throws -> [Int] {
        try ink.shown(on: page(number)).layers.map { layer in
            let file = try #require(ink.file(layer.strokes))
            return try WireJSON.decode(Strokes.self, from: Data(contentsOf: file)).strokes.count
        }.sorted()
    }

    /// PencilKit may finish a stroke once the canvas is off the screen. The document is closed by then, and it is kept.
    @Test func aStrokeFinishedAfterTheDocumentIsClosedIsKept() async throws {
        var screen: InkScreen? = works.screen(target)
        let document = try #require(PDFDocument(url: files.file(target)))
        var view: PDFView? = PDFPane.view(document: document, page: 0, overlay: screen)
        let window = try show(#require(view)).0
        defer { window.isHidden = true }
        screen?.write()
        #expect(try await eventually { view?.layoutIfNeeded(); return screen?.canvas != nil })
        try draw([Self.stroke(Self.bend)], in: #require(screen?.canvas))
        let canvas = try #require(screen?.canvas?.view)

        screen?.close()
        view?.removeFromSuperview()
        weak var closed = screen
        (screen, view) = (nil, nil)
        // Not before the document's own objects are gone: until then its screen keeps the canvas alive.
        #expect(try await eventually { closed == nil })
        canvas.drawing = PKDrawing(strokes: [Self.stroke(Self.bend), Self.stroke([CGPoint(x: 9, y: 9)])])
        canvas.delegate?.canvasViewDrawingDidChange?(canvas)

        #expect(try await eventually { (try? layers(on: 1)) == [2] })
    }

    /// The other window has the pen and does not know the stroke: neither takes the place of the other.
    @Test func aStrokeFinishedAfterAnotherWindowTookThePenStandsBesideWhatThatOneWrites() async throws {
        let (one, view, window) = try open()
        let (two, other, second) = try open()
        defer { [window, second].forEach { $0.isHidden = true } }
        one.write()
        #expect(try await eventually { view.layoutIfNeeded(); return one.canvas != nil })
        let first = try #require(one.canvas)
        draw([Self.stroke(Self.bend)], in: first)
        two.write()
        #expect(try await eventually { other.layoutIfNeeded(); return two.canvas != nil })

        draw([Self.stroke(Self.bend), Self.stroke([CGPoint(x: 9, y: 9)])], in: first)
        let drawn = [Self.stroke(Self.bend), Self.stroke([CGPoint(x: 99, y: 99)]), Self.stroke([CGPoint(x: 199, y: 99)])]
        draw(drawn, in: try #require(two.canvas))

        #expect(try await eventually { (try? layers(on: 1)) == [2, 3] })
    }

    /// What the canvas holds and has not told of goes to the disk too as the app leaves the front.
    @Test func leavingTheFrontSavesWhatTheOpenCanvasHolds() async throws {
        let (screen, view, window) = try open()
        defer { window.isHidden = true }
        screen.write()
        #expect(try await eventually { view.layoutIfNeeded(); return screen.canvas != nil })
        let canvas = try #require(screen.canvas)
        canvas.view.delegate = nil
        canvas.view.drawing = PKDrawing(strokes: [Self.stroke(Self.bend)])
        canvas.view.delegate = canvas

        works.settle()

        #expect(try await eventually { time.steps.count == 2 })
        #expect(try layers(on: 1) == [1])
        screen.close()
    }

    /// The document of the window changes to a file that is no PDF: neither the one before nor its canvas stays, as what is
    /// written would be of another file than the one shown.
    @Test func aDocumentThatDoesNotReadLeavesNoOtherToWriteOn() async throws {
        let app = try AgendaAppTests()
        let broken = try files.put(InputStream(data: Data("no pdf".utf8))).sha256
        func pane(_ blob: String) -> AnyView {
            AnyView(DocumentPane(
                screen: app.services.materials, works: works, blob: blob, file: files.file(blob), attempt: 0, page: 0, slides: nil,
                turned: { _ in }
            ))
        }
        let (window, host) = try app.show(pane(target))
        defer { window.isHidden = true }
        #expect(try await eventually { host.view.layoutIfNeeded(); return Self.pdf(in: host.view) != nil })

        host.rootView = pane(broken)

        #expect(try await eventually { host.view.layoutIfNeeded(); return Self.pdf(in: host.view) == nil }, "the PDF before is still shown")
    }

    private static func pdf(in view: UIView) -> PDFView? {
        if let pdf = view as? PDFView { return pdf }
        return view.subviews.lazy.compactMap { Self.pdf(in: $0) }.first
    }

    /// The list of the documents names each with its pages and its reason: another may be the one that is full.
    @Test func whatCouldNotBeSavedIsToldOfEachDocument() async throws {
        let waiting = files.directory.appending(path: "written")
        try? FileManager.default.removeItem(at: waiting)
        try Data().write(to: waiting)
        let other = String(repeating: "f", count: 64)
        for page in [page(1), page(3), InkPage(target: other, number: 1)] { try keep([Self.stroke(Self.bend)], on: page) }
        #expect(try await eventually { works.unsaved.count == 3 })

        let names: [String: String] = [target: "트리.pdf"]
        let words: String? = InkWords.of(works.unsaved, name: { names[$0] })
        let said: String = try #require(words)

        #expect(said.contains("트리.pdf · 1쪽, 3쪽의 필기를 저장하지 못했습니다. iPad에 남은 공간이"), "\(said)")
        #expect(said.contains("이름을 알 수 없는 문서 · 1쪽의 필기를 저장하지 못했습니다."), "\(said)")

        // Late strokes: the page was opened on another canvas since.
        for number: Int64 in [1, 3] {
            guard case .unsaved(let held, let first) = works.desk.start(on: page(number)) else { throw CocoaError(.fileReadUnknown) }
            guard case .unsaved(_, let second) = works.desk.start(on: page(number)) else { throw CocoaError(.fileReadUnknown) }
            works.desk.keep(held, by: first)
            withExtendedLifetime(second) {}
        }
        #expect(try await eventually { works.unsaved.filter { !$0.isOnThePage }.count == 2 })
        let late: String = InkWords.of(works.unsaved.filter { !$0.isOnThePage }) ?? ""
        #expect(late.contains("1쪽, 3쪽을 떠난 뒤에 끝난 필기를 저장하지 못했습니다."), "\(late)")
        #expect(late.contains("저장 다시 시도") && !late.contains("지우면"), "\(late)")
        try FileManager.default.removeItem(at: waiting)
    }

    final class Turns: ObservableObject {
        @Published var asked = PDFPaneView.Ask(page: 0)
        @Published var current = 0
    }

    struct Pane: View {
        let ink: InkScreen
        let document: PDFDocument
        @ObservedObject var turns: Turns

        var body: some View {
            WrittenPane(
                ink: ink, document: document, page: turns.asked, current: turns.current,
                turn: { turns.asked = PDFPaneView.Ask(page: $0, time: turns.asked.time + 1) }, turned: { turns.current = $0 }
            )
        }
    }

    /// The bar turns the page: the number, the canvas and what was written go with it, and back.
    @Test func thePageTurnedToByTheBarIsTheOneWrittenOn() async throws {
        let screen = works.screen(target)
        let document = try #require(PDFDocument(url: files.file(target)))
        let turns = Turns()
        let (window, host) = try AgendaAppTests().show(AnyView(Pane(ink: screen, document: document, turns: turns)))
        defer { window.isHidden = true }
        func isWriting(on number: Int64) async throws -> Bool {
            try await eventually {
                host.view.layoutIfNeeded()
                return screen.canvas?.page == page(number) && screen.canvas?.view.window != nil
            }
        }
        screen.write()
        #expect(try await isWriting(on: 1))
        draw([Self.stroke(Self.bend)], in: try #require(screen.canvas))

        for (time, index) in [1, 2, 0].enumerated() {
            turns.asked = PDFPaneView.Ask(page: index, time: time + 1)
            #expect(try await isWriting(on: Int64(index) + 1), "\(index)")
            #expect(turns.current == index)
        }
        #expect(screen.canvas?.view.drawing.strokes.count == 1)
        screen.close()
    }

    // MARK: "이 쪽의 필기"

    /// A layer of page 1 with one stroke at the height y, as the feed tells of it. Its overlay is told of when isDrawn, and
    /// its files are here when isHere.
    private func layer(
        _ id: String, at y: CGFloat, by device: String = "another", beside: String? = nil, isDrawn: Bool = true, isHere: Bool = true
    ) throws -> [Change] {
        let drawing = PKDrawing(strokes: [Self.stroke([CGPoint(x: 60, y: y), CGPoint(x: 300, y: y)])])
        let contents = [drawing.dataRepresentation(), try WireJSON.encode(PencilInk.strokes(of: drawing, on: Self.box)), try Data(contentsOf: markedPage())]
        let names = try contents.map { data in
            if isHere { return try files.put(InputStream(data: data)).sha256 }
            var digest = SHA256()
            digest.update(data)
            return digest.hex()
        }
        var data: [String: JSONValue] = [
            "id": .string(id), "rev": .integer(1), "target_blob_sha256": .string(target), "page_number": .integer(1),
            "author_device_id": .string(device), "drawing_blob": .string(names[0]), "strokes_blob": .string(names[1]), "has_ink": .bool(true),
        ]
        data["conflict_of"] = beside.map { .string($0) }
        let layer = Change(entity: .annotationLayer, id: id, rev: 1, deleted: false, data: data)
        guard isDrawn else { return [layer] }
        return [layer, Change(entity: .artifact, id: "overlay-\(id)", rev: 1, deleted: false, data: [
            "id": .string("overlay-\(id)"), "artifact_type": .string("overlay"), "subject_ref": .string("blob:\(names[1])"),
            "job_key": .string("overlay:\(id)"), "pipeline_version": .string("1"), "input_hashes": .array([]),
            "content_blob": .string(names[2]), "created_at": .string("2026-03-02T01:00:00.000Z"),
        ])]
    }

    private func pull(_ changes: [Change]) throws {
        try sync.beginPull()
        let page = ChangesPage(hubID: UITestHub.hubID, epoch: UITestHub.epoch, changes: changes, nextSince: 1, hasMore: false)
        try sync.applyPage(try ReceivedPage(try WireJSON.encode(page)))
    }

    /// "이 쪽의 필기" of page 1 in a window.
    private func openMatters(adopted: @escaping () -> Void = {}) async throws -> (MattersScreen, UIWindow) {
        let screen = MattersScreen(page: page(1), box: Self.box, paper: nil, works: works, adopted: { _ in adopted() })
        let (window, host) = try AgendaAppTests().show(AnyView(MattersSheet(screen: screen, close: {})))
        #expect(try await eventually { host.view.layoutIfNeeded(); return screen.matters != nil })
        return (screen, window)
    }

    @Test func oneOfTwoIsKeptOnceBothWereOnTheScreen() async throws {
        try pull(layer("a", at: 100) + layer("b", at: 300, by: Self.device, beside: "a"))
        let (screen, window) = try await openMatters()
        defer { window.isHidden = true }
        let conflict = try #require(screen.matters?.conflict)
        #expect(try await eventually { screen.hasSeenBoth(conflict) })

        screen.choose(.sibling, of: conflict)

        #expect(try await eventually { screen.matters?.conflict == nil })
        #expect(try ink.shown(on: page(1)).layers.map(\.id) == ["b"] && screen.said == nil)
    }

    /// Both can always be kept, so that the conflict never stays for want of a picture.
    @Test func ofTwoThatAreNotBothDrawnNoneGoes() async throws {
        try pull(layer("a", at: 100, isDrawn: false) + layer("b", at: 300, by: Self.device, beside: "a"))
        let (screen, window) = try await openMatters()
        defer { window.isHidden = true }
        let conflict = try #require(screen.matters?.conflict)
        #expect(try await eventually { screen.seen.contains(conflict.sibling.layer.strokes) })
        guard case .missing? = screen.pictures[conflict.original.layer.strokes] else {
            Issue.record("nothing says why it is not drawn")
            return
        }
        #expect(!screen.hasSeenBoth(conflict))

        screen.choose(.sibling, of: conflict)
        #expect(try await eventually { screen.said == MattersScreen.unseen })
        #expect(try ink.shown(on: page(1)).layers.count == 2)

        screen.choose(.both, of: conflict)
        #expect(try await eventually { screen.matters?.conflict == nil })
        #expect(try ink.shown(on: page(1)).layers.count == 2 && screen.said == nil)
    }

    /// Another window chose, or a pass brought other handwriting, since the sheet was drawn.
    @Test func aChoiceBetweenWhatChangedSinceIsAskedAgain() async throws {
        try pull(layer("a", at: 100) + layer("b", at: 300, by: Self.device, beside: "a"))
        let (screen, window) = try await openMatters()
        defer { window.isHidden = true }
        let conflict = try #require(screen.matters?.conflict)
        #expect(try await eventually { screen.hasSeenBoth(conflict) })
        try pull(layer("a", at: 500))

        screen.choose(.sibling, of: conflict)

        #expect(try await eventually { screen.said == MattersScreen.changed })
        #expect(try await eventually { screen.matters?.conflict?.original.layer.strokes != conflict.original.layer.strokes })
        #expect(try ink.shown(on: page(1)).layers.count == 2)
    }

    /// Nothing is chosen between while a save of the page is on its way, and the open sheet lets the user choose once the pass
    /// told of it.
    @Test func aChoiceWaitsForTheHubWithTheSheetOpen() async throws {
        try pull(layer("a", at: 100) + layer("b", at: 300, by: Self.device, beside: "a"))
        let canvas = try #require(try ink.shown(on: page(1)).canvas)
        #expect(canvas.layerID == "b")
        let drawing = PKDrawing(strokes: [Self.stroke(Self.bend)])
        _ = try ink.save(
            PencilInk.strokes(of: drawing, on: Self.box), drawing: drawing.dataRepresentation(), on: page(1), from: canvas
        )
        let (screen, window) = try await openMatters()
        defer { window.isHidden = true }
        #expect(screen.matters?.isAhead == true)
        screen.choose(.both, of: try #require(screen.matters?.conflict))
        #expect(try await eventually { !screen.isWaiting })
        #expect(try ink.shown(on: page(1)).conflicts.count == 1 && screen.said == nil)

        for blob in try sync.uploads() {
            try sync.onUpload(sha256: blob.sha256, event: .sessionOpened)
            try sync.onUpload(sha256: blob.sha256, event: .hubHasBlob)
        }
        try sync.onResults(sync.nextBatch().map { MutationResult(mutationID: $0.mutationID, result: .applied) })
        try pull(layer("a", at: 100) + layer("b", at: 500, by: Self.device, beside: "a"))
        screen.reload(again: true)

        #expect(try await eventually { screen.matters?.isAhead == false })
        screen.choose(.both, of: try #require(screen.matters?.conflict))
        #expect(try await eventually { screen.matters?.conflict == nil })
        #expect(try ink.shown(on: page(1)).layers.count == 2)
    }

    @Test func theHandwritingOfAnotherDeviceIsThisOnesOnceItsFilesAreHere() async throws {
        try pull(layer("a", at: 100))
        var adopted = 0
        let (screen, window) = try await openMatters { adopted += 1 }
        defer { window.isHidden = true }

        screen.goOn(in: try #require(screen.matters?.others.first))

        #expect(try await eventually { adopted == 1 })
        let shown = try ink.shown(on: page(1))
        #expect(shown.layers.count == 1 && shown.layers.first?.isOwn == true && shown.canvas?.strokes == shown.layers.first?.strokes)
        #expect(try await eventually { screen.matters?.others.isEmpty == true })
    }

    @Test func handwritingWhoseFilesDoNotComeIsNotGoneOnIn() async throws {
        try pull(layer("a", at: 100, isHere: false))
        let (screen, window) = try await openMatters { Issue.record("adopted") }
        defer { window.isHidden = true }

        screen.goOn(in: try #require(screen.matters?.others.first))

        #expect(try await eventually { screen.said?.contains("받지 못해 시작하지 않았습니다") == true })
        #expect(try ink.shown(on: page(1)).layers.map(\.id) == ["a"])
    }

    @Test func aPageWrittenOnIsNeitherChosenOnNorGoneOnIn() async throws {
        try pull(layer("a", at: 100) + layer("b", at: 300, beside: "a"))
        let (screen, window) = try await openMatters { Issue.record("adopted") }
        defer { window.isHidden = true }
        let writing = ink.write(on: page(1))

        screen.goOn(in: try #require(screen.matters?.others.first))
        #expect(try await eventually { screen.said == RejectedScreen.isWrittenOn })
        screen.choose(.both, of: try #require(screen.matters?.conflict))
        #expect(try await eventually { !screen.isWaiting && screen.said == RejectedScreen.isWrittenOn })

        #expect(try ink.shown(on: page(1)).conflicts.count == 1)
        withExtendedLifetime(writing) {}
    }

    /// Handwriting on page 1 that the Hub does not take.
    private func refuseInk() throws {
        let drawing = PKDrawing(strokes: [Self.stroke(Self.bend)])
        _ = try ink.save(PencilInk.strokes(of: drawing, on: Self.box), drawing: drawing.dataRepresentation(), on: page(1), from: nil)
        for blob in try sync.uploads() {
            try sync.onUpload(sha256: blob.sha256, event: .sessionOpened)
            try sync.onUpload(sha256: blob.sha256, event: .hubHasBlob)
        }
        try sync.onResults(sync.nextBatch().map { MutationResult(mutationID: $0.mutationID, result: .rejected, reason: .schema) })
    }

    /// The same row, words and answers as "확인 필요".
    @Test func refusedHandwritingIsSavedAgainFromItsPage() async throws {
        try refuseInk()
        let (screen, window) = try await openMatters()
        defer { window.isHidden = true }
        let entry = try #require(screen.refused(rejected.entries).first)
        #expect(screen.refused(rejected.entries).count == 1)
        let strokes = try #require(entry.ink?.strokes)
        #expect(try await eventually { if case .drawn? = screen.pictures[strokes] { true } else { false } })

        rejected.saveAgain(entry)

        #expect(try await eventually { screen.refused(rejected.entries).isEmpty && screen.matters?.refused.isEmpty == true })
        #expect(try ink.shown(on: page(1)).layers.map(\.strokes) == [strokes])
    }

    /// The sheet and "확인 필요" answer by one RejectedScreen, and no pass comes to have the page read again.
    @Test(arguments: ["버리기", "다시 저장"]) func thePageTellsOfRefusedHandwritingNoMoreOnceItIsAnswered(by answer: String) async throws {
        try refuseInk()
        let (screen, _, window) = try open()
        defer { window.isHidden = true }
        rejected.reload()
        #expect(try await eventually { screen.pages[1]?.refused == 1 })
        let entry = try #require(rejected.entries.first)

        if answer == "버리기" { rejected.discard(entry) } else { rejected.saveAgain(entry) }

        #expect(try await eventually { screen.pages[1]?.refused == 0 }, "the page still counts it")
        #expect(rejected.entries.isEmpty)
        screen.close()
    }

    // MARK: writing as "이 쪽의 필기" closes (#280)

    enum GoingOn: CaseIterable { case adopting, picking }

    /// The height of the stroke of each of the two layers.
    private static let heights: [String: CGFloat] = ["a": 100, "b": 300]

    /// Two layers on page 1 to go on in by way.
    private func pullTwo(for way: GoingOn) throws {
        let device = way == .adopting ? "another" : Self.device
        for id in Self.heights.keys.sorted() { try pull(layer(id, at: Self.heights[id] ?? 0, by: device)) }
    }

    /// Page 1 in a window, with handwriting to go on in by way.
    private func openPane(for way: GoingOn) async throws -> (InkScreen, UIWindow, UIViewController) {
        try pullTwo(for: way)
        return try await openPane(of: works)
    }

    private func openPane(of works: InkWorks) async throws -> (InkScreen, UIWindow, UIViewController) {
        let screen = works.screen(target)
        let document = try #require(PDFDocument(url: files.file(target)))
        let (window, host) = try AgendaAppTests().show(AnyView(Pane(ink: screen, document: document, turns: Turns())))
        window.makeKey()
        #expect(try await eventually { host.view.layoutIfNeeded(); return screen.pages[1]?.layers.count == 2 })
        return (screen, window, host)
    }

    /// "이 쪽의 필기" of screen, once it is all the way up.
    private func openSheet(of screen: InkScreen, over host: UIViewController) async throws -> MattersScreen {
        screen.openMatters(on: nil)
        let matters = try #require(screen.matters)
        #expect(try await eventually { host.presentedViewController?.isBeingPresented == false && matters.matters != nil })
        return matters
    }

    /// Presses for a layer the pen does not go on in yet, and returns its id.
    @discardableResult
    private func goOn(by way: GoingOn, in matters: MattersScreen) throws -> String {
        let shown = try #require(matters.matters)
        let sides = way == .adopting ? shown.others : shown.own
        let side = try #require(sides.first { $0.id != shown.goesOnIn })
        if way == .adopting { matters.goOn(in: side) } else { matters.pick(side) }
        return side.id
    }

    /// Whether the canvas holds the stroke of the layer id alone.
    private func holds(_ id: String, _ canvas: PageCanvas?) -> Bool {
        guard let strokes = canvas?.view.drawing.strokes, strokes.count == 1, let height = Self.heights[id] else { return false }
        return abs(strokes[0].renderBounds.midY - height) < 20
    }

    /// Does work as soon as the sheet of screen is told to close: it is on the screen still.
    private func asTheSheetCloses(_ screen: InkScreen, _ work: @escaping () -> Void) -> AnyCancellable {
        screen.$matters.dropFirst().first { $0 == nil }.receive(on: DispatchQueue.main).sink { _ in work() }
    }

    /// The view under view, or itself, that takes the input when it is offered to each but canvas, the innermost first.
    private static func giveInput(in view: UIView, besides canvas: UIView? = nil) -> UIView? {
        if view === canvas { return nil }
        for inner in view.subviews {
            if let taker = giveInput(in: inner, besides: canvas) { return taker }
        }
        return view.becomeFirstResponder() ? view : nil
    }

    private func hasInput(_ screen: InkScreen) -> Bool { screen.canvas?.view.isFirstResponder == true }

    @Test(arguments: GoingOn.allCases) func writingStartsOnceTheSheetIsGone(by way: GoingOn) async throws {
        let (screen, window, host) = try await openPane(for: way)
        defer { window.isHidden = true }
        let matters = try await openSheet(of: screen, over: host)
        var wasSheetUp: [Bool] = []
        let modes = screen.$mode.dropFirst().sink { if $0 == .writing { wasSheetUp.append(host.presentedViewController != nil) } }
        defer { modes.cancel() }

        let id = try goOn(by: way, in: matters)

        #expect(try await eventually { host.view.layoutIfNeeded(); return screen.canvas != nil })
        #expect(wasSheetUp == [false])
        #expect(holds(id, screen.canvas))
        screen.close()
    }

    /// PDFKit's text had the input before the sheet, and UIKit may give it back there.
    @Test(arguments: GoingOn.allCases) func theCanvasHasTheInputOnceTheSheetIsGone(by way: GoingOn) async throws {
        let (screen, window, host) = try await openPane(for: way)
        defer { window.isHidden = true }
        let pdf = try #require(Self.pdf(in: host.view))
        let text = try #require(Self.giveInput(in: pdf))
        #expect(text.isFirstResponder)
        let matters = try await openSheet(of: screen, over: host)

        try goOn(by: way, in: matters)

        #expect(try await eventually { host.presentedViewController == nil && hasInput(screen) }, "\(type(of: text)) had it before")
        #expect(try await !eventually(times: 20) { !hasInput(screen) }, "the canvas lost it again")
        screen.close()
    }

    /// UIKit gives the canvas its input back as the sheet starts to close. Here something else takes it after that.
    @Test func theCanvasHasTheInputAgainOnceASheetOpenedWhileWritingIsGone() async throws {
        let (screen, window, host) = try await openPane(for: .picking)
        defer { window.isHidden = true }
        screen.write()
        #expect(try await eventually { host.view.layoutIfNeeded(); return hasInput(screen) })
        let canvas = try #require(screen.canvas)
        let pdf = try #require(Self.pdf(in: host.view))
        _ = try await openSheet(of: screen, over: host)
        canvas.view.resignFirstResponder()

        screen.leaveMatters()
        #expect(try await eventually { host.presentedViewController?.isBeingDismissed == true && hasInput(screen) })
        let taker = Self.giveInput(in: pdf, besides: canvas.view)
        #expect(taker != nil && !hasInput(screen) && host.presentedViewController != nil)

        #expect(try await eventually { host.presentedViewController == nil && hasInput(screen) })
        #expect(try await !eventually(times: 20) { !hasInput(screen) }, "the canvas lost it again")
        #expect(screen.canvas === canvas)
        screen.close()
    }

    /// isClosing: the document goes as the sheet closes, otherwise under the open sheet with the press still on its way.
    @Test(arguments: GoingOn.allCases, [true, false])
    func aDocumentClosedWithItsSheetIsNotWrittenOn(by way: GoingOn, isClosing: Bool) async throws {
        let (screen, window, host) = try await openPane(for: way)
        defer { window.isHidden = true }
        let matters = try await openSheet(of: screen, over: host)
        var hasWritten = false
        let modes = screen.$mode.sink { if $0 == .writing { hasWritten = true } }
        defer { modes.cancel() }
        var wasSheetUp = false
        let closing = asTheSheetCloses(screen) {
            wasSheetUp = host.presentedViewController != nil
            screen.close()
        }
        defer { closing.cancel() }

        try goOn(by: way, in: matters)
        if !isClosing { screen.close() }

        #expect(try await eventually { host.presentedViewController == nil && !matters.isWaiting })
        #expect(wasSheetUp)
        #expect(try await !eventually(times: 20) { hasWritten }, "a closed document has the pen")
        #expect(screen.mode == .reading && screen.canvas == nil)
    }

    /// All that runs off the main thread now is over when this returns, and what it has for the main thread waits.
    private func letTheRestEnd() { Thread.sleep(forTimeInterval: 1) }

    /// The user closes the sheet with the press still on its way: that they left counts, whatever the press came to. isLate:
    /// they left once nothing could stop it any more.
    @Test(arguments: GoingOn.allCases, [false, true])
    func aPressThatEndsOnceTheUserLeftStartsNoWriting(by way: GoingOn, isLate: Bool) async throws {
        try pullTwo(for: way)
        let slowed = slowed()
        defer { slowed.store.open() }
        let (screen, window, host) = try await openPane(of: slowed.works)
        defer { window.isHidden = true }
        let matters = try await openSheet(of: screen, over: host)
        var hasWritten = false
        let modes = screen.$mode.sink { if $0 == .writing { hasWritten = true } }
        defer { modes.cancel() }
        let before = try slowed.works.ink.shown(on: page(1)).canvas

        if isLate { slowed.store.shut() }
        try goOn(by: way, in: matters)
        // An adopt asks whether the user is still there before it comes to this gate, and not after.
        if isLate { #expect(try await eventually { slowed.store.isHolding }) }
        #expect(matters.isWaiting)
        screen.leaveMatters()
        slowed.store.open()

        #expect(try await eventually { host.presentedViewController == nil && !matters.isWaiting })
        if isLate { #expect(try slowed.works.ink.shown(on: page(1)).canvas != before, "nothing was done") }
        #expect(try await !eventually(times: 20) { hasWritten })
        #expect(screen.mode == .reading && screen.canvas == nil)
        screen.close()
    }

    /// What was chosen is of the page before, whether that was turned under the open sheet or as it closes.
    @Test(arguments: [true, false]) func aPageTurnedToMeanwhileIsNotWrittenOn(isClosing: Bool) async throws {
        let (screen, window, host) = try await openPane(for: .picking)
        defer { window.isHidden = true }
        let matters = try await openSheet(of: screen, over: host)
        var hasWritten = false
        let modes = screen.$mode.sink { if $0 == .writing { hasWritten = true } }
        defer { modes.cancel() }
        let closing = asTheSheetCloses(screen) { if isClosing { screen.turned(to: 1) } }
        defer { closing.cancel() }
        if !isClosing { screen.turned(to: 1) }

        try goOn(by: .picking, in: matters)

        #expect(try await eventually { host.presentedViewController == nil && screen.number == 2 })
        #expect(try await !eventually(times: 20) { hasWritten })
        screen.close()
    }

    /// Whoever passes waits while it is shut, but not for ever: a test that fails ends.
    private final class Gate: @unchecked Sendable {
        private let condition = NSCondition()
        private var isShut = false
        private var waiting = 0

        var isHolding: Bool {
            condition.lock()
            defer { condition.unlock() }
            return waiting > 0
        }

        func shut() {
            condition.lock()
            isShut = true
            condition.unlock()
        }

        func open() {
            condition.lock()
            isShut = false
            condition.broadcast()
            condition.unlock()
        }

        func pass() {
            condition.lock()
            defer { condition.unlock() }
            waiting += 1
            while isShut && condition.wait(until: Date(timeIntervalSinceNow: 30)) {}
            waiting -= 1
        }
    }

    /// The same handwriting with a gate before the Hub's files, and one before what is read or picked on a page.
    private struct Slowed {
        let works: InkWorks
        let files: MaterialFiles
        let hub: Gate
        let store: Gate
    }

    private func slowed() -> Slowed {
        let copies = HubCopies(directory: root.appending(path: "slow", directoryHint: .isDirectory), now: { 0 })
        let (hub, store) = (Gate(), Gate())
        let slow = MaterialFiles(originals: files, copies: copies, hub: { hub.pass(); return nil }, metered: { false })
        let ink = Handwriting(db: db, files: files, copies: copies, deviceID: { @Sendable in store.pass(); return Self.device })
        return Slowed(works: InkWorks(ink: ink, files: slow, rejected: rejected, time: time), files: slow, hub: hub, store: store)
    }

    /// Page 1 written on, with its canvas on its way until come has its files here. opened: the layer it is of.
    private func openPaneOpening(_ slowed: Slowed) async throws
        -> (screen: InkScreen, window: UIWindow, host: UIViewController, opened: String, come: () -> Void) {
        try pullTwo(for: .picking)
        let shown = try ink.shown(on: page(1))
        let opened = try #require(shown.layers.first { $0.id == shown.canvas?.layerID })
        let places = [opened.drawing, opened.strokes].map { (here: files.file($0), aside: root.appending(path: "\($0)-aside")) }
        for place in places { try FileManager.default.moveItem(at: place.here, to: place.aside) }
        slowed.hub.shut()
        // One open waits for the Hub. That of the canvas waits for this one, and finds the files that came meanwhile.
        DispatchQueue.global().async { _ = try? slowed.files.open(opened.drawing, large: true) }
        #expect(try await eventually { slowed.hub.isHolding })
        let (screen, window, host) = try await openPane(of: slowed.works)
        screen.write()
        #expect(screen.mode == .writing && screen.isOpening)
        return (screen, window, host, opened.id, {
            for place in places { try? FileManager.default.moveItem(at: place.aside, to: place.here) }
            slowed.hub.open()
        })
    }

    /// The canvases screen has had by the time one has the input with the sheet gone, and in the second after.
    private func canvases(of screen: InkScreen, over host: UIViewController) async throws -> [PageCanvas] {
        var canvases: [PageCanvas] = []
        func look() {
            host.view.layoutIfNeeded()
            if let canvas = screen.canvas, canvases.last !== canvas { canvases.append(canvas) }
        }
        #expect(try await eventually { look(); return host.presentedViewController == nil && hasInput(screen) }, "no canvas has the input")
        _ = try await eventually(times: 20) { look(); return false }
        return canvases
    }

    /// The canvas on its way was read before the pick, and its files come while the sheet closes.
    @Test func thePenGoesOnInTheInkPickedWhileAnotherWasBeingOpened() async throws {
        let slowed = slowed()
        defer { slowed.hub.open() }
        let (screen, window, host, opened, come) = try await openPaneOpening(slowed)
        defer { window.isHidden = true }
        let matters = try await openSheet(of: screen, over: host)
        let closing = asTheSheetCloses(screen, come)
        defer { closing.cancel() }

        let id = try goOn(by: .picking, in: matters)

        let canvases = try await canvases(of: screen, over: host)
        #expect(id != opened && canvases.count == 1 && canvases.allSatisfy { holds(id, $0) })
        #expect(screen.mode == .writing && !screen.isOpening && screen.notice == nil)
        screen.close()
    }

    /// The same, but the user leaves before the pick is done: it is done all the same, so what is written goes there. As in
    /// the app, only the sheet holds its screen, and lets go of it.
    @Test(arguments: [false, true]) func thePenGoesOnInTheInkPickedThoughTheUserLeftBeforeItWasDone(isSheetGone: Bool) async throws {
        let slowed = slowed()
        defer { [slowed.hub, slowed.store].forEach { $0.open() } }
        let (screen, window, host, opened, come) = try await openPaneOpening(slowed)
        defer { window.isHidden = true }
        var matters: MattersScreen? = try await openSheet(of: screen, over: host)
        weak var held = matters
        var wasSheetUp: Bool?
        let ends = try #require(matters).$isWaiting.dropFirst(2).sink { _ in wasSheetUp = host.presentedViewController != nil }
        defer { ends.cancel() }

        if isSheetGone { slowed.store.shut() }
        let id = try goOn(by: .picking, in: try #require(matters))
        matters = nil
        screen.leaveMatters()
        if isSheetGone {
            #expect(try await eventually { host.presentedViewController == nil })
            // SwiftUI tells of the end of the sheet about then, and not again.
            try await Task.sleep(for: .milliseconds(500))
            print("[DEBUG-280] the sheet's screen is held as the pick ends: \(held != nil)")
            slowed.store.open()
        }
        #expect(try await eventually { wasSheetUp != nil }, "the screen went before its press was done")
        come()

        #expect(wasSheetUp == !isSheetGone)
        let canvases = try await canvases(of: screen, over: host)
        #expect(id != opened && canvases.count == 1 && canvases.allSatisfy { holds(id, $0) })
        #expect(screen.mode == .writing && !screen.isOpening && screen.notice == nil)
        #expect(try await eventually { held == nil }, "something holds the screen still")
        screen.close()
    }

    /// While writing, the page is turned before the pick is done: the canvas of the page turned to stays.
    @Test func aPickOnThePageBeforeLeavesTheCanvasOfThePageTurnedTo() async throws {
        let slowed = slowed()
        defer { slowed.hub.open() }
        let (screen, window, host, opened, _) = try await openPaneOpening(slowed)
        defer { window.isHidden = true }
        let pdf = try #require(Self.pdf(in: host.view))
        let matters = try await openSheet(of: screen, over: host)

        let id = try goOn(by: .picking, in: matters)
        screen.leaveMatters()
        screen.turned(to: 1)
        PDFPane.go(pdf, to: 1)
        #expect(matters.isWaiting)

        #expect(try await eventually { host.presentedViewController == nil && !matters.isWaiting })
        #expect(try slowed.works.ink.shown(on: page(1)).canvas?.layerID == id && id != opened, "nothing was picked")
        #expect(try await eventually { host.view.layoutIfNeeded(); return screen.canvas?.page == page(2) && hasInput(screen) })
        #expect(try await !eventually(times: 20) { screen.canvas?.page != page(2) })
        #expect(screen.mode == .writing && !screen.isOpening && screen.notice == nil)
        screen.close()
    }

    /// The canvas opened before the pick was done. A stroke on it is not cut off, and the pen goes on in the pick the next time.
    @Test func aStrokeBeingDrawnAsAPickIsDoneStaysWhereItIsDrawn() async throws {
        let slowed = slowed()
        defer { slowed.store.open() }
        try pullTwo(for: .picking)
        let opened = try #require(try ink.shown(on: page(1)).canvas?.layerID)
        let (screen, window, host) = try await openPane(of: slowed.works)
        defer { window.isHidden = true }
        let matters = try await openSheet(of: screen, over: host)
        screen.write()
        letTheRestEnd()
        slowed.store.shut()

        let id = try goOn(by: .picking, in: matters)
        screen.leaveMatters()
        #expect(try await eventually { host.view.layoutIfNeeded(); return screen.canvas != nil })
        let canvas = try #require(screen.canvas)
        #expect(matters.isWaiting && holds(opened, canvas))
        canvas.canvasViewDidBeginUsingTool(canvas.view)
        slowed.store.open()

        #expect(try await eventually { host.presentedViewController == nil && !matters.isWaiting })
        #expect(try await !eventually(times: 20) { screen.canvas !== canvas }, "the canvas went under the pen")
        canvas.canvasViewDidEndUsingTool(canvas.view)
        screen.stop()
        screen.write()
        #expect(try await eventually { host.view.layoutIfNeeded(); return holds(id, screen.canvas) })
        screen.close()
    }

    @Test func writingStartedAsTheSheetClosesHasOneCanvas() async throws {
        let (screen, window, host) = try await openPane(for: .adopting)
        defer { window.isHidden = true }
        let matters = try await openSheet(of: screen, over: host)
        var wasSheetUp = false
        let closing = asTheSheetCloses(screen) {
            wasSheetUp = host.presentedViewController != nil
            screen.write()
        }
        defer { closing.cancel() }

        try goOn(by: .adopting, in: matters)

        let canvases = try await canvases(of: screen, over: host)
        #expect(wasSheetUp && canvases.count == 1, "a second canvas took the place of the first")
        screen.close()
    }

    // MARK: words

    @Test func whoAndWhenAreToldAsFarAsTheyAreKnown() throws {
        try pull(layer("a", at: 100) + layer("b", at: 300, by: Self.device, beside: "a", isDrawn: false))
        let conflict = try #require(try ink.matters(on: page(1)).conflict)

        #expect(MattersWords.who(conflict.original) == "다른 기기" && MattersWords.who(conflict.sibling) == "이 iPad")
        #expect(MattersWords.when(conflict.original)?.hasPrefix("Hub가 그린 때: ") == true)
        #expect(MattersWords.when(conflict.sibling) == nil)
        #expect(MattersWords.lost(conflict.sibling) == "다른 필기(이 iPad)는 모든 기기에서 사라지고, 앱에서 되돌릴 수 없습니다.")
    }

    @Test func aPageSaysWhatIsNotDrawnWithoutSayingThatThereIsNone() {
        #expect(InkWords.of(InkPages.Page(), unreadable: false).isEmpty)
        var page = InkPages.Page(missing: .notDrawn, conflicts: 1, refused: 2)
        let said = InkWords.of(page, unreadable: false)
        #expect(said.count == 3 && said[0].contains("2개") && said[1].contains("어긋난") && said[2].contains("그리지 못했습니다"))
        let whileWritten: [String] = InkWords.of(page, unreadable: false, isWritten: true)
        #expect(said[0].contains("보이지 않습니다"))
        #expect(!whileWritten[0].contains("보이지 않습니다"))
        page.showsBefore = true
        #expect(InkWords.of(page, unreadable: true).suffix(2).first == "바뀌기 전의 필기를 보입니다.")
    }
}
