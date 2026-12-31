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

    private(set) var viewers: ViewerAppTests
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

    @Test(arguments: SidebarSection.allCases) func eachScreenIsBesideTheDocumentAndNotUnderIt(section: SidebarSection) async throws {
        let window = try await viewers.window(at: section, size: Self.wide)
        defer { window.isHidden = true }
        let pdf = try await openTree(in: window)

        #expect(try await app.eventually {
            window.layoutIfNeeded()
            return row(in: window).map { $0.minX >= frame(pdf).maxX && $0.maxX <= window.bounds.maxX } == true
        }, "\(String(describing: row(in: window))) \(frame(pdf))")
        #expect(isBeforeTheUser(pdf, in: window))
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
    private func told(in window: UIWindow) -> [String] { elements(in: window).map { $0.accessibilityLabel ?? "" } }

    private func elements(in window: UIWindow) -> [NSObject] {
        window.layoutIfNeeded()
        func found(_ object: NSObject) -> [NSObject] {
            if object.accessibilityElementsHidden || (object as? UIView)?.isHidden == true { return [] }
            if object.isAccessibilityElement { return [object] }
            if let elements = object.accessibilityElements as? [NSObject], !elements.isEmpty { return elements.flatMap(found) }
            return (object as? UIView)?.subviews.flatMap(found) ?? []
        }
        return found(window)
    }

    /// Presses the button of this label as VoiceOver does, once it is there.
    private func press(_ label: String, in window: UIWindow) async throws {
        func button() -> NSObject? { elements(in: window).first { $0.accessibilityLabel == label } }
        #expect(try await app.eventually { button() != nil }, "\(label): \(told(in: window))")
        #expect(try #require(button()).accessibilityActivate(), "\(label) does nothing")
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

    /// The narrowest pane and the largest text: what the header has no room for is in its menu. A compact window has the more
    /// room as nothing leads to the sidebar there.
    @Test(arguments: [false, true]) func theHeaderOffersAllItHasInTheNarrowestPane(isCompact: Bool) async throws {
        // The page has handwriting to choose between.
        viewers = try ViewerAppTests(trouble: "two-inks")
        try turnAccessibilityOn()
        let window = try await viewers.window(at: .notes, size: CGSize(width: 420, height: 1000))
        defer { window.isHidden = true }
        window.traitOverrides.preferredContentSizeCategory = .accessibilityExtraExtraExtraLarge
        window.traitOverrides.horizontalSizeClass = isCompact ? .compact : .regular
        window.makeKeyAndVisible()
        let pdf = try await openTree(in: window)
        let more = isCompact ? [] : ["사이드바 보기", "더 보기"]
        let viewer = try viewers.viewer(0), ink = try #require(viewer.ink)
        #expect(try await app.eventually { ink.pages[1].map { $0.conflicts > 0 } == true })
        func isInTheMenu() -> Bool { told(in: window).contains("더 보기") }
        #expect(try await app.eventually { isInTheMenu() || told(in: window).contains("이 쪽의 필기") })
        #expect(try await app.eventually { (["닫기"] + more).allSatisfy(told(in: window).contains) }, "\(told(in: window))")
        #expect(frame(pdf).width == 420)
        let all = ["화면으로", "필기", "이 쪽의 필기", "문서", "텍스트"]
        for element in elements(in: window) where (["닫기", "트리.pdf"] + more + all).contains(element.accessibilityLabel ?? "") {
            let place = element.accessibilityFrame
            #expect(place.minX >= 0 && place.maxX <= 420, "\(element.accessibilityLabel ?? "") \(place)")
        }

        if isInTheMenu() { try await press("더 보기", in: window) }

        func offered() -> [String] { (window.windowScene?.windows ?? []).flatMap(told) }
        #expect(try await app.eventually { all.allSatisfy(offered().contains) }, "\(offered())")
    }

    // MARK: what a page behind the document leaves

    /// Two pages under one controller, each shown or not, or gone (nil): their view takes no touch while one of them is not
    /// shown, and is given back though the page that was not shown is gone.
    @Test func aPageThatGoesBehindTheDocumentGivesItsViewBack() async throws {
        func page(_ isShown: Bool) -> some View {
            let panes = StudyPanes.of(width: 700, largeText: false, document: isShown ? .behind : .beside)
            return Color.clear.pageOfTheScreen()
                .environment(\.pane, ScreenPane(panes: panes, isCompact: false, isLeft: false, under: 0, measured: { _ in }))
        }
        func pages(_ one: Bool?, _ other: Bool?) -> AnyView {
            AnyView(ZStack {
                if let one { page(one) }
                if let other { page(other) }
            })
        }
        let (window, host) = try app.show(pages(true, true))
        defer { window.isHidden = true }
        for (one, other) in [(true, true), (false, true), (false, false), (nil, false), (nil, nil), (false, false), (true, false), (true, true)] as [(Bool?, Bool?)] {
            host.rootView = pages(one, other)
            for _ in 0..<6 {
                window.layoutIfNeeded()
                try await Task.sleep(for: .milliseconds(50))
            }
            #expect(host.view.isUserInteractionEnabled == (one != false && other != false), "\(String(describing: one)) \(String(describing: other))")
        }
    }

    /// #176 decision 3: the text typed on the screen the document hides still keeps the window, which says so where the user is.
    @Test func thatAnItemWaitsIsSaidUnderTheDocumentThatHidesTheScreen() async throws {
        try turnAccessibilityOn()
        let text = WindowText(routes: app.services.routes, announcer: app.services.announcer)
        text.changed(UUID())
        let window = try await viewers.window(at: .notes, size: Self.narrow, text: text)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        let pdf = try await openTree(in: window, page: 1)
        let height = frame(pdf).height

        app.presenter.tapped("reminder:\(AgendaAppTests.task):1772496000000")

        func line() -> NSObject? { elements(in: window).first { $0.accessibilityLabel == WindowText.waiting } }
        #expect(try await app.eventually { line() != nil }, "\(told(in: window))")
        #expect(try await app.eventually { window.layoutIfNeeded(); return frame(pdf).height < height })
        let place = try #require(line()).accessibilityFrame
        #expect(place.minY >= frame(pdf).maxY - 1 && place.maxY <= window.bounds.maxY, "\(place) \(frame(pdf))")
        #expect(isBeforeTheUser(pdf, in: window) && page(of: pdf) == 1)
        try await resize(window, to: Self.wide)
        #expect(line() == nil, "the screen beside the document says it itself")
        try await resize(window, to: Self.narrow)

        try await press("열지 않기", in: window)
        #expect(try await app.eventually { line() == nil })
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

    /// The page asked for is before the user from its top, where its title is.
    @Test(arguments: [
        (CGSize(width: 1376, height: 1032), false, false), (CGSize(width: 1376, height: 1032), true, false),
        (CGSize(width: 1376, height: 1032), false, true), (CGSize(width: 700, height: 1000), false, false),
        (CGSize(width: 1032, height: 1376), false, true),
    ]) func aPageOpensAtItsTop(size: CGSize, isSidebarShut: Bool, isTextLargest: Bool) async throws {
        let window = try await viewers.window(at: .notes, size: size)
        defer { window.isHidden = true }
        if isTextLargest { window.traitOverrides.preferredContentSizeCategory = .accessibilityExtraExtraExtraLarge }
        if isSidebarShut { try #require(splitView(in: window.rootViewController)).hide(.primary) }
        try await resize(window, to: size)

        let pdf = try await openTree(in: window, page: 1)
        try await resize(window, to: size)

        let shown = try #require(pdf.document?.page(at: 1))
        let top = pdf.convert(shown.bounds(for: .cropBox), from: shown).minY
        #expect((-1...20).contains(top), "\(top)")
        // Where the reader has gone since is not taken back.
        try pdf.go(to: #require(pdf.document?.page(at: 0)))
        try await resize(window, to: CGSize(width: size.width - 40, height: size.height))
        #expect(page(of: pdf) == 0)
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

    /// What the user began beside a screen they had chosen goes on as the window has room for one: the document is what they
    /// work on.
    @Test func whatOneWorksOnComesToTheFrontAsTheWindowBecomesNarrow() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        let pdf = try await openTree(in: window, page: 1)
        let viewer = try viewers.viewer(0)
        let ink = try #require(viewer.ink)

        viewer.showScreen()
        _ = try await write(in: window)
        try await resize(window, to: Self.narrow)
        #expect(ink.mode == .writing && isBeforeTheUser(pdf, in: window))

        ink.stop()
        try await resize(window, to: Self.wide)
        viewer.showScreen()
        ink.openMatters(on: nil)
        #expect(ink.matters != nil)
        try await resize(window, to: Self.narrow)
        #expect(ink.matters != nil && viewer.state.stand == .beside)
        ink.leaveMatters()
    }

    // MARK: behind

    /// In a compact window the sidebar is a page in the place of the screen, and the bar of the screen leads there. The document
    /// is before it or behind it as with a screen.
    @Test func aCompactWindowGoesToTheSidebarAndBack() async throws {
        try turnAccessibilityOn()
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        let pdf = try await openTree(in: window, page: 1)
        let viewer = try viewers.viewer(0)
        let split = try #require(splitView(in: window.rootViewController))
        func isSidebarBeforeTheUser() -> Bool { lists(in: window).contains { Self.isSidebar($0) && isBeforeTheUser($0, in: window) } }
        // The sidebar is beside the detail as the window becomes narrow, and stays there though the document has the detail alone.
        split.show(.primary)
        viewer.showAlone(true)
        #expect(try await app.eventually { window.layoutIfNeeded(); return isSidebarBeforeTheUser() && isBeforeTheUser(pdf, in: window) })
        viewer.showAlone(false)
        func becomes(_ width: UIUserInterfaceSizeClass, _ size: CGSize) async throws {
            window.traitOverrides.horizontalSizeClass = width
            try await resize(window, to: size)
        }
        /// The rows the sidebar shows as chosen. The section itself does not change here, where no scene keeps it.
        func rows() -> [IndexPath] { lists(in: window).first(where: Self.isSidebar)?.indexPathsForSelectedItems ?? [] }
        func toSidebar() async throws {
            split.children.lazy.compactMap { $0 as? UINavigationController }.first?.popViewController(animated: true)
            #expect(try await app.eventually { window.layoutIfNeeded(); return isSidebarBeforeTheUser() }, "nothing leads to the sidebar")
            #expect(try await app.eventually { window.layoutIfNeeded(); return rows().isEmpty }, "a row still chosen leads away from the sidebar: \(rows())")
        }

        try await becomes(.compact, CGSize(width: 420, height: 900))
        #expect(split.isCollapsed && isBeforeTheUser(pdf, in: window))
        #expect(!told(in: window).contains("사이드바 보기"))
        let canvas = try await write(in: window)
        viewers.draw([Viewers.stroke(100)], untoldIn: canvas)
        let ink = try #require(viewer.ink)

        try await press("화면으로", in: window)
        #expect(try await app.eventually { window.layoutIfNeeded(); return ink.mode == .reading && isScreenBeforeTheUser(in: window) })
        #expect(try await app.eventually { viewers.strokes(of: ink.target, on: 2) == 1 })
        try await toSidebar()

        try await press("문서로", in: window)
        #expect(try await app.eventually { window.layoutIfNeeded(); return isBeforeTheUser(pdf, in: window) && !isSidebarBeforeTheUser() })
        #expect(try await app.eventually { window.layoutIfNeeded(); return frame(pdf).minY < 140 }, "the bar of the sidebar left its room: \(frame(pdf))")
        #expect(try await app.eventually { let told = told(in: window); return told.contains("닫기") && !told.contains("저장 공간") }, "\(told(in: window))")
        #expect(page(of: pdf) == 1)
        try await press("화면으로", in: window)
        #expect(try await app.eventually { window.layoutIfNeeded(); return isSidebarBeforeTheUser() })

        // The screen is still the one chosen before.
        for _ in 0..<2 {
            try await becomes(.regular, Self.wide)
            #expect(try await app.eventually { window.layoutIfNeeded(); return bar("노트", in: window) != nil && isBeforeTheUser(pdf, in: window) && isScreenBeforeTheUser(in: window) })
            #expect(try await app.eventually { window.layoutIfNeeded(); return rows().count == 1 }, "no row is chosen beside its screen")
            try await becomes(.compact, CGSize(width: 420, height: 900))
            try await toSidebar()
        }
        try await becomes(.regular, Self.wide)

        // The document has the window, though the sidebar is the page under it.
        viewer.showDocument()
        try await becomes(.compact, CGSize(width: 420, height: 900))
        #expect(try await app.eventually { window.layoutIfNeeded(); return isBeforeTheUser(pdf, in: window) && frame(pdf).minX == 0 && frame(pdf).width == 420 }, "\(frame(pdf))")
    }

    /// What the list of "할 일" says while the user is at the sidebar of a compact window, nobody saw.
    @Test func whatFailsWhileTheUserIsAtTheSidebarOfACompactWindowIsToldOnceTheyAreBack() async throws {
        let window = try await viewers.window(at: .agenda, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        let split = try #require(splitView(in: window.rootViewController))
        window.traitOverrides.horizontalSizeClass = .compact
        try await resize(window, to: CGSize(width: 420, height: 900))
        split.children.lazy.compactMap { $0 as? UINavigationController }.first?.popViewController(animated: true)
        #expect(try await app.eventually {
            window.layoutIfNeeded()
            return lists(in: window).contains { Self.isSidebar($0) && isBeforeTheUser($0, in: window) }
        }, "nothing leads to the sidebar")
        try app.parts.link.betweenPasses { try UITestHub.fillTheDisk(in: app.directory) }
        let elsewhere = app.services.agenda.window(), release = await app.holdTheStore()
        elsewhere.startNew()
        elsewhere.fill { $0.title = "보고서" }
        elsewhere.saveNew()
        elsewhere.closeNew()
        release.signal()

        #expect(try await app.eventually { !app.services.agenda.state.lost.isEmpty })
        #expect(try await !app.eventually(times: 20) { !app.told.texts.isEmpty }, "told while the sidebar is before the list: \(app.told.texts)")

        window.traitOverrides.horizontalSizeClass = .regular
        try await resize(window, to: Self.wide)
        #expect(try await app.eventually { app.told.texts.count == 1 }, "never told: \(app.told.texts)")
    }

    private static func isSidebar(_ list: UICollectionView) -> Bool {
        list.numberOfSections == 1 && list.numberOfItems(inSection: 0) == SidebarSection.allCases.count
    }

    private func splitView(in controller: UIViewController?) -> UISplitViewController? {
        guard let controller else { return nil }
        return (controller as? UISplitViewController) ?? controller.children.lazy.compactMap { self.splitView(in: $0) }.first
    }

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

    private func field(in view: UIView) -> UITextField? { first(UITextField.self, in: view) }

    private func first<V: UIView>(_ kind: V.Type, in view: UIView) -> V? {
        (view as? V) ?? view.subviews.lazy.compactMap { self.first(kind, in: $0) }.first
    }

    /// The first row of the screen pressed.
    private func pressFirstRow(in window: UIWindow, of count: Int) async throws {
        #expect(try await app.eventually { window.layoutIfNeeded(); return list(in: window)?.numberOfItems(inSection: 0) == count })
        let rows = try #require(list(in: window)), first = IndexPath(item: 0, section: 0)
        rows.delegate?.collectionView?(rows, performPrimaryActionForItemAt: first)
        rows.delegate?.collectionView?(rows, didSelectItemAt: first)
    }

    /// The first note opened in its editor, which is a page of "노트", and the text of its body.
    private func openNote(in window: UIWindow) async throws -> UITextView {
        try await pressFirstRow(in: window, of: 3)
        #expect(try await app.eventually { window.layoutIfNeeded(); return first(UITextView.self, in: window) != nil }, "no editor opened")
        #expect(window.rootViewController?.presentedViewController == nil, "the editor is a sheet")
        return try #require(first(UITextView.self, in: window))
    }

    /// What is typed keeps the input as the window changes, and the pen takes it as it comes down (decision 8).
    @Test(arguments: [SidebarSection.link, .notes]) func thePenTakesTheInputBackFromTheOtherPane(section: SidebarSection) async throws {
        let window = try await viewers.window(at: section, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        let note = section == .notes ? try await openNote(in: window) : nil
        _ = try await openTree(in: window)
        let canvas = try await write(in: window)
        #expect(try await app.eventually { canvas.view.isFirstResponder })
        let address: UIView = try note ?? #require(field(in: window))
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

    /// What is typed in a sheet of the screen goes on as the document comes before that screen.
    @Test func aSheetOfTheScreenIsUsedOnAsTheWindowBecomesNarrow() async throws {
        let window = try await viewers.window(at: .conflicts, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        _ = try await openTree(in: window)
        app.services.conflicts.reload()
        #expect(try await app.eventually { app.services.conflicts.records.count == 1 })
        try await pressFirstRow(in: window, of: 1)
        let root = try #require(window.rootViewController)
        #expect(try await app.eventually { root.presentedViewController.map { first(UISegmentedControl.self, in: $0.view) != nil } == true })
        let sheet = try #require(root.presentedViewController)
        #expect(try #require(first(UISegmentedControl.self, in: sheet.view)).isEnabled)

        try await resize(window, to: Self.narrow)

        #expect(root.presentedViewController === sheet)
        let choice = try #require(first(UISegmentedControl.self, in: sheet.view))
        choice.selectedSegmentIndex = 2
        choice.sendActions(for: .valueChanged)
        #expect(try await app.eventually { first(UITextView.self, in: sheet.view)?.becomeFirstResponder() == true }, "the sheet over the hidden screen takes no text")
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
        // As the Tab key does.
        _ = address.becomeFirstResponder()
        #expect(try await app.eventually { !address.isFirstResponder }, "a field nobody sees takes the keys")
        try await resize(window, to: Self.wide)

        #expect(field(in: window) === address && address.text == "https://hub")
    }

    // MARK: the note editor

    /// Its text, its field and the input stay as what it cites opens beside it, and the text as the document comes before it
    /// and goes (#178 decision 9).
    @Test func aNoteIsTypedInBesideTheDocumentItsEvidenceOpens() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        let body = try await openNote(in: window)
        #expect(body.becomeFirstResponder())
        body.insertText("고친 글")
        let typed = try #require(body.text)
        #expect(typed.contains("고친 글"))

        let pdf = try await openTree(in: window, page: 1)
        #expect(try await app.eventually { window.layoutIfNeeded(); return frame(body).minX >= frame(pdf).maxX }, "\(frame(body)) \(frame(pdf))")
        #expect(first(UITextView.self, in: window) === body && body.isFirstResponder && body.text == typed)
        for size in [CGSize(width: 1032, height: 1376), Self.narrow, Self.wide] {
            try await resize(window, to: size)
            #expect(body.window === window && body.text == typed && page(of: pdf) == 1, "\(size)")
        }
        #expect(isBeforeTheUser(pdf, in: window) && isBeforeTheUser(body, in: window))
    }

    @Test func aPDFOpenedWhileNobodyTypesHasTheInput() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()

        let pdf = try await openTree(in: window)

        #expect(try await app.eventually { pdf.hasInput() })
    }

    /// How the typing of a note ended before "이 쪽의 필기" of the document was opened.
    enum TypingEnd: CaseIterable {
        case besideTheDocument
        /// The document came before the note, in a window with room for one.
        case underTheDocument
        /// The document was behind the note then.
        case overTheDocument
    }

    /// The canvas may lose the input once that sheet is gone otherwise (#280). That the focus goes there too shows in no test here:
    /// the focus system of the test host focuses nothing.
    @Test(arguments: TypingEnd.allCases) func thePDFHasTheInputUnderItsHandwritingAfterANoteWasTyped(end: TypingEnd) async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        if end != .besideTheDocument { try await resize(window, to: Self.narrow) }
        let body = try await openNote(in: window)
        #expect(body.becomeFirstResponder())
        let pdf = try await openTree(in: window)
        let viewer = try viewers.viewer(0), ink = try #require(viewer.ink)
        if end == .overTheDocument {
            viewer.showScreen()
            #expect(try await app.eventually { window.layoutIfNeeded(); return isBeforeTheUser(body, in: window) && !isBeforeTheUser(pdf, in: window) })
            #expect(body.becomeFirstResponder())
        }
        if end != .underTheDocument { body.resignFirstResponder() }
        viewer.showDocument()
        #expect(try await app.eventually {
            window.layoutIfNeeded()
            return isBeforeTheUser(pdf, in: window) && !body.isFirstResponder && ink.views[1] != nil
        })

        ink.openMatters(on: nil)

        #expect(ink.matters != nil && pdf.hasInput())
        ink.leaveMatters()
    }

    @Test func theHandwritingOfAPageLeavesTheInputWithWhoeverTypes() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        let body = try await openNote(in: window)
        _ = try await openTree(in: window)
        let ink = try #require(try viewers.viewer(0).ink)
        #expect(try await app.eventually { window.layoutIfNeeded(); return ink.views[1] != nil })
        #expect(body.becomeFirstResponder())

        ink.openMatters(on: nil)

        #expect(ink.matters != nil && body.isFirstResponder)
        ink.leaveMatters()
    }

    @Test func theHandwritingOfAPageLeavesTheKeyboardOfAnotherWindow() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide), other = try await viewers.window(at: .notes, size: Self.wide)
        defer { [window, other].forEach { $0.isHidden = true } }
        let pdf = try await openTree(in: window)
        let ink = try #require(try viewers.viewer(0).ink)
        #expect(try await app.eventually { window.layoutIfNeeded(); return ink.views[1] != nil })
        other.makeKeyAndVisible()
        let body = try await openNote(in: other)
        #expect(body.becomeFirstResponder())
        Self.letGo(pdf)
        #expect(!window.hasInput())

        ink.openMatters(on: nil)

        #expect(pdf.hasInput())
        #expect(try await app.eventually { window.rootViewController?.presentedViewController?.isBeingPresented == false })
        #expect(body.isFirstResponder && other.isKeyWindow)
        ink.leaveMatters()
    }

    private static func letGo(_ view: UIView) {
        view.subviews.forEach(letGo)
        view.resignFirstResponder()
    }

    @Test func theNextDocumentLeavesTheInputWithWhoeverTypes() async throws {
        let window = try await viewers.window(at: .notes, size: Self.wide)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        let body = try await openNote(in: window)
        #expect(body.becomeFirstResponder())
        let first = try await openTree(in: window).document
        #expect(body.isFirstResponder)

        let next = try await openTree(in: window, page: 1)

        #expect(try await app.eventually { window.layoutIfNeeded(); return Viewers.pdf(in: window)?.document !== first })
        try await Task.sleep(for: .milliseconds(300))
        #expect(body.isFirstResponder, "the next document took the input: \(next.hasInput())")
    }

    /// The note is the page it was before the user went to the sidebar of a compact window (#176 decision 3).
    @Test func aNoteTypedInHoldsACompactWindowAgainOnceTheUserIsBack() async throws {
        let text = WindowText(routes: app.services.routes, announcer: app.services.announcer)
        let window = try await viewers.window(at: .notes, size: Self.wide, text: text)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        let split = try #require(splitView(in: window.rootViewController))
        window.traitOverrides.horizontalSizeClass = .compact
        try await resize(window, to: CGSize(width: 420, height: 900))
        try await openNote(in: window).insertText("고친 글")
        #expect(try await app.eventually { !text.unsaved.isEmpty })

        split.children.lazy.compactMap { $0 as? UINavigationController }.first?.popViewController(animated: true)
        #expect(try await app.eventually { window.layoutIfNeeded(); return lists(in: window).contains { Self.isSidebar($0) && isBeforeTheUser($0, in: window) } })
        #expect(try await app.eventually { text.unsaved.isEmpty })
        let sidebar = try #require(lists(in: window).first(where: Self.isSidebar))
        let row = IndexPath(item: try #require(SidebarSection.allCases.firstIndex(of: .notes)), section: 0)
        sidebar.selectItem(at: row, animated: false, scrollPosition: [])
        sidebar.delegate?.collectionView?(sidebar, performPrimaryActionForItemAt: row)
        sidebar.delegate?.collectionView?(sidebar, didSelectItemAt: row)

        #expect(try await app.eventually { window.layoutIfNeeded(); return first(UITextView.self, in: window).map { isBeforeTheUser($0, in: window) } == true })
        #expect(try await app.eventually { !text.unsaved.isEmpty }, "the typed note no longer holds the window")
    }

    @Test func whatIsTypedInANoteOfOneWindowIsNotInTheOther() async throws {
        let one = try await viewers.window(at: .notes, size: Self.wide), other = try await viewers.window(at: .notes, size: Self.wide)
        defer { [one, other].forEach { $0.isHidden = true } }
        let (body, same) = (try await openNote(in: one), try await openNote(in: other))
        let before = same.text
        #expect(body.text == before)

        body.insertText("고친 글")

        try await Task.sleep(for: .milliseconds(300))
        #expect(body.text != before && same.text == before)
    }

    /// The list goes on where the note was opened from.
    @Test func theListIsWhereItWasOnceTheEditorCloses() async throws {
        try app.parts.link.betweenPasses {
            for number in 1...60 { _ = try app.parts.items.create(ItemData(kind: .note, title: "노트 \(number)", fields: [:])) }
        }
        app.services.notes.reload()
        try turnAccessibilityOn()
        let window = try await viewers.window(at: .notes)
        defer { window.isHidden = true }
        window.makeKeyAndVisible()
        #expect(try await app.eventually { window.layoutIfNeeded(); return list(in: window)?.numberOfItems(inSection: 0) == 63 })
        let rows = try #require(list(in: window)), row = IndexPath(item: 50, section: 0)
        rows.scrollToItem(at: row, at: .centeredVertically, animated: false)
        rows.layoutIfNeeded()
        rows.delegate?.collectionView?(rows, performPrimaryActionForItemAt: row)
        rows.delegate?.collectionView?(rows, didSelectItemAt: row)
        #expect(try await app.eventually { window.layoutIfNeeded(); return first(UITextView.self, in: window) != nil })

        try await press("닫기", in: window)

        #expect(try await app.eventually {
            window.layoutIfNeeded()
            return list(in: window)?.indexPathsForVisibleItems.contains(row) == true
        }, "\(list(in: window)?.indexPathsForVisibleItems.count ?? 0) rows from the top")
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

    /// A screen with a sheet of its own under the viewer's dialogs, as a record over "충돌".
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
