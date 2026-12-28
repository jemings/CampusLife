import AVFoundation
import CampusLifeKit
import Foundation
import PDFKit
import PencilKit
import SwiftUI
import Testing
import UIKit
import Wire

@testable import CampusLife

/// The document open beside the screen of its window, before it and behind it (#178 decisions 1 to 4, 6 and 8), in windows of
/// the sizes that turning the iPad, Split View and Stage Manager give. Which panes a width shows is the kit's, tested there.
@MainActor
@Suite(.serialized)
final class PanesAppTests {
    typealias Viewers = ViewerAppTests

    let viewers: ViewerAppTests
    var app: AgendaAppTests { viewers.app }

    private static let wide = CGSize(width: 1376, height: 1032)
    private static let narrow = CGSize(width: 700, height: 1000)

    init() throws {
        viewers = try ViewerAppTests()
    }

    // MARK: what is on the screen

    private func resize(_ window: UIWindow, to size: CGSize) async throws {
        window.frame = CGRect(origin: .zero, size: size)
        for _ in 0..<10 {
            window.layoutIfNeeded()
            try await Task.sleep(for: .milliseconds(50))
        }
    }

    private func bar(_ title: String, in window: UIWindow) -> UINavigationBar? {
        func bars(in view: UIView) -> [UINavigationBar] {
            (view as? UINavigationBar).map { [$0] } ?? view.subviews.flatMap { bars(in: $0) }
        }
        return bars(in: window).first { $0.topItem?.title == title }
    }

    private func lists(in view: UIView) -> [UICollectionView] {
        (view as? UICollectionView).map { [$0] } ?? view.subviews.flatMap { lists(in: $0) }
    }

    /// The list the page of the screen shown in window is, as of "노트" and "강의".
    private func list(in window: UIWindow) -> UICollectionView? {
        lists(in: window).first { list in
            (0..<list.numberOfSections).map { list.numberOfItems(inSection: $0) }.reduce(0, +) != SidebarSection.allCases.count
        }
    }

    /// Where the first row of the screen is: its list goes under the document as it goes under the sidebar.
    private func row(in window: UIWindow) -> CGRect? {
        list(in: window)?.visibleCells.map(frame).min { $0.minY < $1.minY }
    }

    /// Whether the first row is what a touch in its middle reaches, and is drawn.
    private func isScreenBeforeTheUser(in window: UIWindow) -> Bool {
        guard let list = list(in: window), let row = row(in: window) else { return false }
        return isBeforeTheUser(list, in: window, at: CGPoint(x: row.midX, y: row.midY))
    }

    private func frame(_ view: UIView) -> CGRect { view.convert(view.bounds, to: nil) }

    /// Whether view is drawn and is what a touch in its middle reaches.
    private func isBeforeTheUser(_ view: UIView, in window: UIWindow, at place: CGPoint? = nil) -> Bool {
        var above: UIView? = view
        while let one = above {
            if one.isHidden || one.alpha < 0.01 || one.layer.opacity < 0.01 { return false }
            above = one.superview
        }
        let middle = CGPoint(x: frame(view).midX, y: frame(view).midY)
        return window.hitTest(place ?? middle, with: nil)?.isDescendant(of: view) == true
    }

    private func page(of pdf: PDFView) -> Int? { pdf.currentPage.flatMap { pdf.document?.index(for: $0) } }

    /// "트리.pdf" open at page in the first window of the test, and drawn there.
    private func openTree(in window: UIWindow, page: Int = 0) async throws -> PDFView {
        let entry = try await viewers.entry()
        try viewers.viewer(0).view(entry, page: page)
        #expect(try await app.eventually {
            window.layoutIfNeeded()
            return Viewers.pdf(in: window).map { self.page(of: $0) == page } == true
        })
        return try #require(Viewers.pdf(in: window))
    }

    private func write(in window: UIWindow) async throws -> PageCanvas {
        let viewer = try viewers.viewer(0)
        viewer.ink?.write()
        #expect(try await app.eventually { window.layoutIfNeeded(); return viewer.ink?.canvas?.view.window != nil })
        return try #require(viewer.ink?.canvas)
    }

    // MARK: beside

    @Test func aDocumentOpensBesideTheScreenWhichStays() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        // More than the one row that says there is no note.
        #expect(try await app.eventually {
            window.layoutIfNeeded()
            return isScreenBeforeTheUser(in: window) && list(in: window).map { $0.numberOfItems(inSection: 0) > 1 } == true
        })
        let before = try #require(list(in: window)), whole = try #require(row(in: window))

        let pdf = try await openTree(in: window)

        #expect(try await app.eventually { window.layoutIfNeeded(); return row(in: window).map { $0.width < whole.width } == true })
        #expect(list(in: window) === before, "the screen was made anew")
        let beside = try #require(row(in: window)), split = frame(pdf)
        #expect((300...440).contains(beside.width) && split.width >= 420 && split.maxX <= beside.minX, "\(split) \(beside)")
        #expect(isBeforeTheUser(pdf, in: window) && isScreenBeforeTheUser(in: window))

        try viewers.viewer(0).showAlone(true)
        #expect(try await app.eventually { window.layoutIfNeeded(); return frame(pdf).width >= split.width + 340 })
        #expect(isBeforeTheUser(pdf, in: window) && !isScreenBeforeTheUser(in: window))
        #expect(row(in: window)?.width == beside.width, "\(String(describing: row(in: window))) \(beside)")
        try viewers.viewer(0).showAlone(false)
        #expect(try await app.eventually { window.layoutIfNeeded(); return isScreenBeforeTheUser(in: window) })
        #expect(Viewers.pdf(in: window) === pdf && list(in: window) === before)

        try viewers.viewer(0).close(.view)
        #expect(try await app.eventually { window.layoutIfNeeded(); return row(in: window) == whole }, "\(String(describing: row(in: window))) \(whole)")
    }

    /// A page the screen pushes, as a lecture, is beside the document too, and goes with its screen.
    @Test func aPagePushedIsBesideTheDocument() async throws {
        let window = try await viewers.window(at: .lectures, size: Self.wide)
        defer { window.isHidden = true }
        let pdf = try await openTree(in: window)
        let root = try #require(list(in: window))
        for item in 0..<root.numberOfItems(inSection: 0) {
            root.delegate?.collectionView?(root, performPrimaryActionForItemAt: IndexPath(item: item, section: 0))
            root.delegate?.collectionView?(root, didSelectItemAt: IndexPath(item: item, section: 0))
        }

        #expect(try await app.eventually { window.layoutIfNeeded(); return list(in: window).map { $0 !== root } == true }, "no lecture opened")
        #expect(try await app.eventually { window.layoutIfNeeded(); return isScreenBeforeTheUser(in: window) })
        #expect(Viewers.pdf(in: window) === pdf && isBeforeTheUser(pdf, in: window), "the lecture is over the document")
        #expect(try #require(row(in: window)).minX >= frame(pdf).maxX)
        try viewers.viewer(0).showAlone(true)
        #expect(try await app.eventually { window.layoutIfNeeded(); return !isScreenBeforeTheUser(in: window) && isBeforeTheUser(pdf, in: window) })
    }

    /// The bar is the screen's alone, and goes where the document has the whole detail.
    @Test func theBarIsTheScreensAlone() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        func isBarThere() -> Bool { bar("노트", in: window).map { isBeforeTheUser($0, in: window) } == true }
        #expect(try await app.eventually { window.layoutIfNeeded(); return isBarThere() })

        _ = try await openTree(in: window)
        #expect(isBarThere() && bar("트리.pdf", in: window) == nil)
        try viewers.viewer(0).showAlone(true)
        #expect(try await app.eventually { window.layoutIfNeeded(); return !isBarThere() })
        try viewers.viewer(0).showAlone(false)
        #expect(try await app.eventually { window.layoutIfNeeded(); return isBarThere() })

        try await resize(window, to: Self.narrow)
        #expect(!isBarThere())
        try viewers.viewer(0).showScreen()
        #expect(try await app.eventually { window.layoutIfNeeded(); return isBarThere() })
        #expect(bar("트리.pdf", in: window) == nil)
    }

    // MARK: what VoiceOver is told

    /// SwiftUI makes its elements only for a process whose accessibility is on, and as it draws: before the window is made.
    private func turnAccessibilityOn() throws {
        typealias Turn = @convention(c) (Int32) -> Void
        let library = try #require(dlopen("/usr/lib/libAccessibility.dylib", RTLD_NOW))
        unsafeBitCast(try #require(dlsym(library, "_AXSApplicationAccessibilitySetEnabled")), to: Turn.self)(1)
    }

    /// What the system reads of window. XCUITest lists what is hidden from VoiceOver too.
    private func told(in window: UIWindow) -> [String] {
        window.layoutIfNeeded()
        func labels(_ object: NSObject) -> [String] {
            if object.accessibilityElementsHidden || (object as? UIView)?.isHidden == true { return [] }
            if object.isAccessibilityElement { return [object.accessibilityLabel ?? ""] }
            if let elements = object.accessibilityElements as? [NSObject], !elements.isEmpty { return elements.flatMap(labels) }
            return (object as? UIView)?.subviews.flatMap(labels) ?? []
        }
        return labels(window)
    }

    @Test func onlyWhatIsShownIsTold() async throws {
        try turnAccessibilityOn()
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        _ = try await openTree(in: window)
        // No button of the bar is waited for: the window is wider than the simulator's screen, past which one is not always told of.
        let (document, screen, bar) = (["닫기", "필기", "1 / 3쪽"], ["트리 정리, 트리는 비선형 구조다."], ["노트", "새 노트"])
        func tells(_ said: [String], not unsaid: [String]) async throws -> Bool {
            try await app.eventually {
                let heard = told(in: window)
                return said.allSatisfy(heard.contains) && !unsaid.contains(where: heard.contains)
            }
        }

        #expect(try await tells(document + screen, not: []), "\(told(in: window))")
        try viewers.viewer(0).showAlone(true)
        #expect(try await tells(document, not: screen + bar))
        try await resize(window, to: Self.narrow)
        try viewers.viewer(0).showScreen()
        #expect(try await tells(screen + ["문서로"], not: document))
        try viewers.viewer(0).showDocument()
        #expect(try await tells(document, not: screen + bar + ["문서로"]))
    }

    // MARK: other sizes

    private static let sizes = [
        CGSize(width: 1032, height: 1376), narrow, CGSize(width: 1376, height: 600), CGSize(width: 507, height: 1032),
        CGSize(width: 860, height: 700), wide,
    ]

    /// zoom: one the reader set; nil for a page fitted to its pane, which stays fitted.
    @Test(arguments: [nil, 1.7]) func thePageStaysAsTheWindowChangesItsSize(zoom: Double?) async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        let pdf = try await openTree(in: window, page: 1)
        if let zoom {
            pdf.scaleFactor = zoom
            PDFPane.go(pdf, to: 1)
        }
        try await resize(window, to: Self.wide)

        for size in Self.sizes {
            try await resize(window, to: size)
            #expect(Viewers.pdf(in: window) === pdf, "\(size)")
            #expect(page(of: pdf) == 1, "\(size)")
            #expect(try viewers.viewer(0).state.open?.page == 1, "\(size)")
            #expect(abs(pdf.scaleFactor - (zoom ?? pdf.scaleFactorForSizeToFit)) < 0.01, "\(size): \(pdf.scaleFactor)")
        }
    }

    /// The pen is on the page all the while, though the user went to a screen in the sidebar before: the page they write on
    /// comes first where there is room for one.
    @Test func aStrokeDrawnWhileTheWindowChangesStaysOnItsPage() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        let pdf = try await openTree(in: window, page: 1)
        let viewer = try viewers.viewer(0)
        let target = try #require(viewer.ink?.target)
        let canvas = try await write(in: window)
        #expect(canvas.page.number == 2)
        viewer.showScreen()
        #expect(viewer.ink?.mode == .writing, "beside the screen the writing goes on")
        canvas.view.delegate?.canvasViewDidBeginUsingTool?(canvas.view)

        for size in Self.sizes {
            try await resize(window, to: size)
            #expect(viewer.ink?.canvas === canvas && canvas.view.window === window, "\(size)")
            #expect(viewer.ink?.mode == .writing && page(of: pdf) == 1, "\(size)")
            #expect(isBeforeTheUser(canvas.view, in: window), "\(size)")
        }
        canvas.view.delegate?.canvasViewDidEndUsingTool?(canvas.view)
        canvas.view.drawing = PKDrawing(strokes: [Viewers.stroke(100)])

        #expect(try await app.eventually { viewers.strokes(of: target, on: 2) == 1 })
        #expect(viewers.strokes(of: target, on: 1) == nil && viewers.strokes(of: target, on: 3) == nil)
    }

    // MARK: behind

    @Test func behindTheScreenTheDocumentStaysOpenAndOnlyTheWritingEnds() async throws {
        let window = try await viewers.window(at: .notes, size: Self.narrow)
        defer { window.isHidden = true }
        let pdf = try await openTree(in: window, page: 1)
        let viewer = try viewers.viewer(0)
        #expect(isBeforeTheUser(pdf, in: window) && !isScreenBeforeTheUser(in: window))
        let (open, ink) = (viewer.state.open, try #require(viewer.ink))
        let canvas = try await write(in: window)
        viewers.draw([Viewers.stroke(100)], untoldIn: canvas)

        viewer.showScreen()

        #expect(try await app.eventually { window.layoutIfNeeded(); return ink.mode == .reading })
        #expect(try await app.eventually { viewers.strokes(of: ink.target, on: 2) == 1 })
        #expect(isScreenBeforeTheUser(in: window) && !isBeforeTheUser(pdf, in: window))
        #expect(frame(pdf).width >= 320 && frame(pdf).height >= 320, "\(frame(pdf))")
        #expect(viewer.state.open == open && viewer.ink === ink)
        #expect(try await app.eventually(times: 5) { (try? viewers.words(on: window))?.contains("문서로") == true }, "nothing leads back")

        try await resize(window, to: Self.wide)
        #expect(isBeforeTheUser(pdf, in: window), "beside the screen it is not behind it")
        try await resize(window, to: Self.narrow)
        viewer.showDocument()
        #expect(try await app.eventually { window.layoutIfNeeded(); return isBeforeTheUser(pdf, in: window) })
        #expect(Viewers.pdf(in: window) === pdf && page(of: pdf) == 1 && viewer.state.open?.page == 1)
        #expect(try await write(in: window).view.drawing.strokes.count == 1)
    }

    @Test func aRecordingBehindTheScreenPlaysOnAndEndsOnceClosed() async throws {
        await LecturesAppTests.mediaWarmUp.value
        let recording = try viewers.put(UITestHub.recordingData(seconds: 60), "audio/mp4")
        let window = try await viewers.window(at: .notes, size: Self.narrow)
        defer { window.isHidden = true }
        let player = try await viewers.openRecording(recording, in: 0)
        let viewer = try viewers.viewer(0)
        #expect(player.rate == 0)
        viewer.playback?.play(from: 0)
        #expect(try await viewers.isPlaying(player))

        viewer.showScreen()
        try await resize(window, to: Self.wide)
        try await resize(window, to: Self.narrow)

        #expect(player.rate == 1 && viewer.playback?.player === player)
        viewer.close(.view)
        #expect(player.rate == 0 && viewer.playback == nil)
    }

    /// The words of a purge are read where the user is.
    @Test func thePurgeOfADocumentBehindIsSaidUnderTheScreen() async throws {
        let window = try await viewers.window(at: .notes, size: Self.narrow)
        defer { window.isHidden = true }
        _ = try await openTree(in: window)
        let viewer = try viewers.viewer(0)
        viewer.showScreen()

        app.hub.purge("attachment", UITestHub.attachment)
        try viewers.pass()

        #expect(try await app.eventually { viewer.state.open?.step == .purged })
        #expect(
            try await app.eventually(times: 5) { (try? viewers.words(on: window))?.contains("Hub에서지워진자료입니다") == true },
            "the user is not told"
        )
        #expect(try !viewers.words(on: window).contains("문서로"))
        viewer.close(.view)
        #expect(try await app.eventually(times: 5) { (try? viewers.words(on: window))?.contains("Hub에서지워진자료입니다") == false })
    }

    // MARK: the input

    private func field(in view: UIView) -> UITextField? {
        (view as? UITextField) ?? view.subviews.lazy.compactMap { self.field(in: $0) }.first
    }

    /// What is typed keeps the input as the window changes, and the pen takes it as it comes down (decision 8).
    @Test func thePenTakesTheInputBackFromTheOtherPane() async throws {
        let window = try await viewers.window(at: .link, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        _ = try await openTree(in: window)
        let canvas = try await write(in: window)
        #expect(try await app.eventually { canvas.view.isFirstResponder })
        let address = try #require(field(in: window))
        #expect(address.becomeFirstResponder() && !canvas.view.isFirstResponder)

        for size in [CGSize(width: 1376, height: 700), CGSize(width: 1250, height: 820), Self.wide] {
            try await resize(window, to: size)
            #expect(address.isFirstResponder, "\(size)")
            #expect(!canvas.view.isFirstResponder, "\(size)")
        }

        canvas.view.delegate?.canvasViewDidBeginUsingTool?(canvas.view)
        #expect(canvas.view.isFirstResponder && !address.isFirstResponder)
        canvas.view.delegate?.canvasViewDidEndUsingTool?(canvas.view)
    }

    /// Behind the document a field has no input, as nobody sees it, and keeps what was typed in it.
    @Test func whatIsTypedStaysAsTheDocumentComesBeforeIt() async throws {
        let window = try await viewers.window(at: .link, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        let pdf = try await openTree(in: window)
        let address = try #require(field(in: window))
        #expect(address.becomeFirstResponder())
        address.insertText("https://hub")

        try await resize(window, to: Self.narrow)
        #expect(isBeforeTheUser(pdf, in: window) && !address.isFirstResponder)
        try await resize(window, to: Self.wide)

        #expect(field(in: window) === address && address.text == "https://hub")
    }

    // MARK: what the viewer asks and says

    @Test func savingAFileElsewhereLeavesTheDocumentOpenAndWrittenOn() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        let pdf = try await openTree(in: window, page: 1)
        let viewer = try viewers.viewer(0)
        let canvas = try await write(in: window)
        let open = viewer.state.open

        viewer.export(try await viewers.entry())
        let root = try #require(window.rootViewController)
        #expect(try await app.eventually { root.presentedViewController != nil && viewer.state.saving != nil })
        try await Task.sleep(for: .seconds(1))
        #expect(viewer.state.open == open && viewer.ink?.canvas === canvas && viewer.ink?.mode == .writing)

        viewer.close(.export)
        #expect(try await app.eventually { root.presentedViewController == nil })
        #expect(viewer.state.open == open && Viewers.pdf(in: window) === pdf && page(of: pdf) == 1)
        #expect(viewer.ink?.canvas === canvas && viewer.ink?.mode == .writing)
    }

    /// A screen with a sheet of its own under the viewer's dialogs, as the note editor over "노트".
    private struct WithSheet: View {
        final class Asked: ObservableObject { @Published var isOpen = true }

        @ObservedObject var asked: Asked
        let viewer: ViewerScreen

        var body: some View {
            NavigationSplitView {
                Text("사이드바")
            } detail: {
                Text("화면").sheet(isPresented: $asked.isOpen) { Text("편집기") }
            }
            .modifier(ViewerDialogs(viewer: viewer, toPairing: {}))
        }
    }

    private func alert(over window: UIWindow) -> UIAlertController? {
        var top = window.rootViewController
        while let next = top?.presentedViewController {
            if let alert = next as? UIAlertController { return alert }
            top = next
        }
        return nil
    }

    /// The editor closes as its evidence is pressed, and that this one opens nothing is known before the sheet is gone.
    @Test func whyNothingOpenedIsSaidThoughASheetIsClosing() async throws {
        let viewer = app.services.materials.window(works: app.services.ink)
        let asked = WithSheet.Asked()
        let (window, host) = try app.show(AnyView(WithSheet(asked: asked, viewer: viewer)))
        defer { window.isHidden = true }
        #expect(try await app.eventually { host.presentedViewController != nil })
        try await Task.sleep(for: .seconds(1))

        asked.isOpen = false
        viewer.miss("이 근거를 이 iPad에서 열지 못함")

        #expect(try await app.eventually { alert(over: window)?.title == "이 근거를 이 iPad에서 열지 못함" })
        try await Task.sleep(for: .seconds(1))
        #expect(alert(over: window) != nil && viewer.state.missed != nil, "it went before it was read")
    }
}
