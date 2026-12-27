import AVFoundation
import CampusLifeKit
import Foundation
import PDFKit
import PencilKit
import SwiftUI
import Testing
import UIKit
import Vision
import Wire

@testable import CampusLife

/// What two windows of the app have open of "Hub의 자료" (#178 decisions 5 and 6): each its own, for as long as the window
/// lasts, whatever it shows. The rules of an open are the kit's, tested there.
@MainActor
@Suite(.serialized)
final class ViewerAppTests {
    /// Its Hub has "트리.pdf", of three pages.
    let app: AgendaAppTests
    var services: AppServices { app.services }
    /// What the windows have open, in the order they were made; nil once a window let go of it. Held weakly, as a test that
    /// holds it does not see SwiftUI let go of it (#280).
    private var made: [() -> ViewerScreen?] = []

    init() throws {
        app = try AgendaAppTests()
    }

    // MARK: windows

    /// A window of the app on the simulator's screen, which shows section.
    private func window(at section: SidebarSection = .materials) async throws -> UIWindow {
        let number = made.count
        let (shown, _) = try app.show(AnyView(RootView(services: services, section: section, viewer: { [unowned self] in
            let viewer = services.materials.window(works: services.ink)
            made.append { [weak viewer] in viewer }
            return viewer
        }).environment(\.scenePhase, .active)))
        #expect(try await app.eventually { shown.layoutIfNeeded(); return made.count == number + 1 })
        return shown
    }

    private func viewer(_ number: Int) throws -> ViewerScreen { try #require(made[number]()) }

    /// Whether window shows a screen or a document of this title.
    private func shows(_ title: String, _ window: UIWindow) -> Bool {
        func bars(in view: UIView) -> [UINavigationBar] {
            (view as? UINavigationBar).map { [$0] } ?? view.subviews.flatMap { bars(in: $0) }
        }
        window.layoutIfNeeded()
        return bars(in: window).contains { $0.topItem?.title == title }
    }

    /// The words on window as the system reads them off its picture, without their spaces: what SwiftUI draws is in no UIKit
    /// view, and its accessibility is there for no test in the app's own process.
    private func words(on window: UIWindow) throws -> String {
        window.layoutIfNeeded()
        let picture = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
            window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
        }
        let reading = VNRecognizeTextRequest()
        reading.recognitionLanguages = ["ko-KR"]
        try VNImageRequestHandler(cgImage: #require(picture.cgImage)).perform([reading])
        return (reading.results ?? []).compactMap { $0.topCandidates(1).first?.string }.joined().filter { !$0.isWhitespace }
    }

    private func entry() async throws -> MaterialShelf.Entry {
        services.reload()
        func found() -> MaterialShelf.Entry? {
            services.materials.shelf.courses.flatMap(\.entries).first { $0.attachment.originalFilename == "트리.pdf" }
                ?? services.materials.shelf.unfiled.first { $0.attachment.originalFilename == "트리.pdf" }
        }
        #expect(try await app.eventually { found() != nil })
        return try #require(found())
    }

    @Test func aDocumentOpenedInOneWindowIsNotOverTheOther() async throws {
        let entry = try await entry()
        let one = try await window()
        let file = app.directory.appending(path: "copy")
        try Data("자료".utf8).write(to: file)
        let copy = try viewer(0).exportCopy(of: file, name: "저장할 자료.pdf")
        let other = try await window()
        defer { [one, other].forEach { $0.isHidden = true } }

        try viewer(0).view(entry)

        #expect(try await app.eventually { shows("트리.pdf", one) })
        try await Task.sleep(for: .seconds(1))
        #expect(try viewer(1).state.open == nil && !shows("트리.pdf", other))
        #expect(FileManager.default.fileExists(atPath: copy.path), "the second window took what the first saves")

        try viewer(1).open(.page(blob: #require(entry.viewedBlob), page: 1), name: "그래프.pdf")
        #expect(try await app.eventually { shows("그래프.pdf", other) })
        try await Task.sleep(for: .seconds(1))
        #expect(shows("트리.pdf", one) && !shows("그래프.pdf", one))
    }

    @Test func aDocumentClosedInOneWindowStaysInTheOther() async throws {
        let entry = try await entry()
        let (one, other) = (try await window(), try await window())
        defer { [one, other].forEach { $0.isHidden = true } }
        try viewer(0).view(entry)
        try viewer(1).view(entry)
        #expect(try await app.eventually { shows("트리.pdf", one) && shows("트리.pdf", other) })

        try viewer(0).close(.view)

        #expect(try await app.eventually { !shows("트리.pdf", one) })
        try await Task.sleep(for: .seconds(1))
        #expect(shows("트리.pdf", other))
        #expect(try viewer(1).ink != nil)
    }

    // MARK: leaving the screen

    private static func pdf(in view: UIView) -> PDFView? {
        if let pdf = view as? PDFView { return pdf }
        return view.subviews.lazy.compactMap { Self.pdf(in: $0) }.first
    }

    private static func stroke(_ y: CGFloat) -> PKStroke {
        InkAppTests.stroke([CGPoint(x: 60, y: y), CGPoint(x: 300, y: y)])
    }

    /// Puts strokes on canvas as PencilKit does before it tells of them.
    private func draw(_ strokes: [PKStroke], untoldIn canvas: PageCanvas) {
        canvas.view.delegate = nil
        canvas.view.drawing = PKDrawing(strokes: strokes)
        canvas.view.delegate = canvas
    }

    private func strokes(of target: String, on number: Int64) -> Int? {
        guard let layer = try? app.parts.ink.shown(on: InkPage(target: target, number: number)).layers.last,
              let file = app.parts.ink.file(layer.strokes), let data = try? Data(contentsOf: file)
        else { return nil }
        return try? WireJSON.decode(Strokes.self, from: data).strokes.count
    }

    /// What this window has open, drawn as MaterialsView draws it.
    struct Drawn: View {
        @ObservedObject var viewer: ViewerScreen

        var body: some View {
            if let session = viewer.state.open {
                MaterialViewer(viewer: viewer, session: session, close: {}, toPairing: {}, exported: { _ in })
            }
        }
    }

    /// What the window number has open, drawn beside it: once taken off the screen, only the window holds it.
    private func drawn(_ number: Int) throws -> (shown: UIWindow, host: UIHostingController<AnyView>) {
        try app.show(AnyView(Drawn(viewer: viewer(number))))
    }

    private static let elsewhere = AnyView(Text("다른 화면"))

    @Test func aDocumentOffTheScreenStaysOpenInItsWindowAndOnlyTheWritingStops() async throws {
        let entry = try await entry()
        let target = try #require(entry.viewedBlob)
        let one = try await window(at: .link)
        try viewer(0).view(entry)
        let (shown, host) = try drawn(0)
        defer { [one, shown].forEach { $0.isHidden = true } }
        #expect(try await app.eventually { shown.layoutIfNeeded(); return Self.pdf(in: shown) != nil })
        let open = try #require(viewer(0).state.open)
        let ink = try ObjectIdentifier(#require(viewer(0).ink))
        try viewer(0).ink?.write()
        #expect(try await app.eventually { shown.layoutIfNeeded(); return made[0]()?.ink?.canvas?.view.window != nil })
        try draw([Self.stroke(100)], untoldIn: #require(viewer(0).ink?.canvas))

        host.rootView = Self.elsewhere

        #expect(try await app.eventually { shown.layoutIfNeeded(); return made[0]()?.ink?.mode == .reading })
        #expect(try await app.eventually { strokes(of: target, on: 1) == 1 })
        try await Task.sleep(for: .seconds(1))
        #expect(Self.pdf(in: shown) == nil)
        #expect(try viewer(0).state.open == open)
        #expect(try viewer(0).ink.map { ObjectIdentifier($0) } == ink)
        #expect(try viewer(0).document != nil)
    }

    /// Back on the screen the document is at the page the reader was on, and is written on again.
    @Test func aDocumentThatComesBackIsAtItsPageAndIsWrittenOnAgain() async throws {
        let entry = try await entry()
        let viewer = services.materials.window(works: services.ink)
        viewer.view(entry)
        let (window, host) = try app.show(AnyView(Drawn(viewer: viewer)))
        defer { window.isHidden = true }
        func page() -> Int? { Self.pdf(in: host.view).flatMap { pdf in pdf.currentPage.flatMap { pdf.document?.index(for: $0) } } }
        func isWriting(on number: Int64) async throws -> Bool {
            try await app.eventually {
                host.view.layoutIfNeeded()
                return viewer.ink?.canvas?.page.number == number && viewer.ink?.canvas?.view.window != nil
            }
        }
        #expect(try await app.eventually { host.view.layoutIfNeeded(); return page() == 0 })
        // Turned to by the reader, not asked for.
        try PDFPane.go(#require(Self.pdf(in: host.view)), to: 2)
        #expect(try await app.eventually { viewer.state.open?.page == 2 && page() == 2 })
        viewer.ink?.write()
        #expect(try await isWriting(on: 3))
        try draw([Self.stroke(100)], untoldIn: #require(viewer.ink?.canvas))
        #expect(viewer.ink?.views.isEmpty == false)

        host.rootView = Self.elsewhere
        #expect(try await app.eventually { host.view.layoutIfNeeded(); return page() == nil && viewer.ink?.mode == .reading })
        #expect(try await app.eventually { viewer.ink?.views.isEmpty == true }, "the ink keeps the pages of a pane that is gone")
        host.rootView = AnyView(Drawn(viewer: viewer))

        #expect(try await app.eventually { host.view.layoutIfNeeded(); return page() == 2 })
        #expect(viewer.state.open?.page == 2 && viewer.ink?.number == 3)
        viewer.ink?.write()
        #expect(try await isWriting(on: 3))
        #expect(viewer.ink?.canvas?.view.drawing.strokes.count == 1)

        // Its text is another thing on the screen: the writing stops, and the document stays open.
        viewer.show(text: true)
        #expect(try await app.eventually { host.view.layoutIfNeeded(); return page() == nil && viewer.ink?.mode == .reading })
        viewer.close(.view)
        #expect(viewer.ink == nil && viewer.document == nil)
    }

    /// The document of the window changes to a file that is no PDF: neither the one before nor its canvas stays, as what is
    /// written would be of another file than the one shown.
    @Test func aDocumentThatDoesNotReadLeavesNoOtherToWriteOn() async throws {
        let entry = try await entry()
        let viewer = services.materials.window(works: services.ink)
        viewer.view(entry)
        let (window, host) = try app.show(AnyView(Drawn(viewer: viewer)))
        defer { window.isHidden = true }
        #expect(try await app.eventually { host.view.layoutIfNeeded(); return Self.pdf(in: host.view) != nil })
        viewer.ink?.write()
        #expect(try await app.eventually { host.view.layoutIfNeeded(); return viewer.ink?.canvas != nil })
        let before = try #require(viewer.ink)
        let broken = try put(Data("no pdf".utf8), Material.pdf)

        viewer.open(.page(blob: broken, page: 0), name: "깨진 자료.pdf")

        #expect(before.mode == .reading && before.canvas == nil)
        #expect(try await app.eventually { viewer.isUnreadable })
        #expect(try await app.eventually { host.view.layoutIfNeeded(); return Self.pdf(in: host.view) == nil }, "the PDF before is still shown")
        #expect(viewer.document == nil && viewer.ink !== before)
    }

    /// Has the Hub hold data, and this iPad know of it. Returns its sha256.
    private func put(_ data: Data, _ mime: String) throws -> String {
        let sha = app.hub.attach(data, as: Self.other, role: mime == Material.pdf ? "file" : "audio_segment", mime: mime)
        _ = try app.parts.link.sync(allowLarge: true)
        return sha
    }

    private static let other = "5e7a9c1b-3d5f-4b7d-9f1b-3d5f7b9d1f3b"

    // MARK: the sound

    /// Opens a recording of a minute in the window number, and returns its player.
    private func openRecording(_ blob: String, in number: Int) async throws -> AVPlayer {
        try viewer(number).open(.media(blob: blob, offsetMs: 0), name: "녹음 1", mediaType: "audio/mp4")
        #expect(try await app.eventually { made[number]()?.playback?.player?.currentItem?.status == .readyToPlay })
        return try #require(viewer(number).playback?.player)
    }

    private func isPlaying(_ player: AVPlayer) async throws -> Bool {
        try await app.eventually { player.timeControlStatus == .playing }
    }

    @Test func aRecordingOffTheScreenPlaysOnAndEndsOnceClosed() async throws {
        await LecturesAppTests.mediaWarmUp.value
        let recording = try put(UITestHub.recordingData(seconds: 60), "audio/mp4")
        let one = try await window(at: .link)
        let player = try await openRecording(recording, in: 0)
        let (shown, host) = try drawn(0)
        defer { [one, shown].forEach { $0.isHidden = true } }
        #expect(try await app.eventually { shows("녹음 1", shown) })
        #expect(player.rate == 0)
        try viewer(0).playback?.play(from: 0)
        #expect(try await isPlaying(player))

        host.rootView = Self.elsewhere

        #expect(try await app.eventually { !shows("녹음 1", shown) })
        try await Task.sleep(for: .seconds(1))
        #expect(player.rate == 1)
        #expect(try viewer(0).playback?.player === player)

        try viewer(0).close(.view)
        #expect(player.rate == 0)
        #expect(try viewer(0).playback == nil)
    }

    /// Whichever way it is played: by a line of its transcript, or by the player's own controls.
    @Test func onlyTheWindowPlayedLastSounds() async throws {
        await LecturesAppTests.mediaWarmUp.value
        let recording = try put(UITestHub.recordingData(seconds: 60), "audio/mp4")
        let windows = [try await window(at: .link), try await window(at: .link)]
        defer { windows.forEach { $0.isHidden = true } }
        let one = try await openRecording(recording, in: 0)
        let other = try await openRecording(recording, in: 1)
        try viewer(0).playback?.play(from: 0)
        #expect(try await isPlaying(one))

        other.play()
        #expect(try await isPlaying(other))
        #expect(try await app.eventually { one.rate == 0 })
        #expect(other.rate == 1)

        try viewer(0).playback?.play(from: 0)
        #expect(try await isPlaying(one))
        #expect(try await app.eventually { other.rate == 0 })
        #expect(one.rate == 1)
    }

    // MARK: a window that is closed

    private func close(_ window: UIWindow) {
        window.rootViewController = nil
        window.isHidden = true
    }

    @Test func aClosedWindowIsLetGoOfAndItsSoundStops() async throws {
        await LecturesAppTests.mediaWarmUp.value
        let recording = try put(UITestHub.recordingData(seconds: 60), "audio/mp4")
        let one = try await window(at: .link)
        let player = try await openRecording(recording, in: 0)
        try viewer(0).playback?.play(from: 0)
        #expect(player.rate == 1)

        close(one)

        #expect(try await app.eventually { made[0]() == nil }, "the window's viewer is still held")
        #expect(try await app.eventually { player.rate == 0 })
    }

    @Test func aClosedWindowLeavesWhatWasDrawnOnTheDiskAndThePenToAnother() async throws {
        let entry = try await entry()
        let target = try #require(entry.viewedBlob)
        let one = try await window(at: .link)
        try viewer(0).view(entry)
        #expect(try await app.eventually { made[0]()?.document != nil })
        let pdf = PDFPane.view(document: try #require(viewer(0).document), page: 0, overlay: try viewer(0).ink)
        let (paper, host) = try app.show(AnyView(EmptyView()))
        defer { paper.isHidden = true }
        pdf.frame = host.view.bounds
        host.view.addSubview(pdf)
        try viewer(0).ink?.write()
        #expect(try await app.eventually { pdf.layoutIfNeeded(); return made[0]()?.ink?.canvas != nil })
        weak var ink = try viewer(0).ink
        try draw([Self.stroke(100), Self.stroke(200)], untoldIn: #require(viewer(0).ink?.canvas))

        close(one)

        #expect(try await app.eventually { made[0]() == nil && ink == nil }, "the window's viewer is still held")
        #expect(try await app.eventually { strokes(of: target, on: 1) == 2 })
        let another = services.ink.screen(target)
        another.write()
        #expect(another.mode == .writing && another.notice == nil)
        another.close()
    }

    // MARK: what is no longer the Hub's (#178 decision 10)

    /// The PDF of the shelf open and written on in one window with strokes the desk was not told of yet, a recording played in
    /// the next, and the PDF once more in a third.
    private func openInThree() async throws -> (windows: [UIWindow], target: String, player: AVPlayer) {
        await LecturesAppTests.mediaWarmUp.value
        let recording = try put(UITestHub.recordingData(seconds: 60), "audio/mp4")
        let entry = try await entry()
        let target = try #require(entry.viewedBlob)
        let windows = [try await window(at: .link), try await window(at: .link), try await window()]
        try viewer(0).view(entry)
        let (paper, _) = try drawn(0)
        #expect(try await app.eventually { paper.layoutIfNeeded(); return Self.pdf(in: paper) != nil })
        try viewer(0).ink?.write()
        #expect(try await app.eventually { paper.layoutIfNeeded(); return made[0]()?.ink?.canvas?.view.window != nil })
        try draw([Self.stroke(100), Self.stroke(200)], untoldIn: #require(viewer(0).ink?.canvas))
        let player = try await openRecording(recording, in: 1)
        try viewer(1).playback?.play(from: 0)
        #expect(try await isPlaying(player))
        try viewer(2).view(entry)
        #expect(try await app.eventually { windows[2].layoutIfNeeded(); return Self.pdf(in: windows[2]) != nil })
        return (windows + [paper], target, player)
    }

    /// As the app does after each pass.
    private func pass() throws {
        _ = try app.parts.link.sync(allowLarge: true)
        services.reload()
    }

    @Test func whatTheHubPurgedIsClosedInEveryWindowAndTheWindowSaysSo() async throws {
        let (windows, target, player) = try await openInThree()
        defer { windows.forEach { $0.isHidden = true } }

        app.hub.purge("attachment", Self.other)
        try pass()
        #expect(try await app.eventually { player.rate == 0 && made[1]()?.playback == nil })
        #expect(try viewer(1).state.open?.step == .purged)
        #expect(try viewer(0).document != nil && viewer(2).document != nil, "another file was purged")

        app.hub.purge("attachment", UITestHub.attachment)
        try pass()

        for number in [0, 2] {
            #expect(try await app.eventually { made[number]()?.state.open?.step == .purged })
            #expect(try viewer(number).ink == nil && viewer(number).document == nil)
        }
        #expect(try await app.eventually { strokes(of: target, on: 1) == 2 }, "what was drawn is lost")
        #expect(try await app.eventually { windows[2].layoutIfNeeded(); return Self.pdf(in: windows[2]) == nil })
        #expect(shows("트리.pdf", windows[2]), "the window does not say which it was")
        #expect(
            try await app.eventually(times: 5) { (try? words(on: windows[2]))?.contains("Hub에서지워진자료입니다") == true },
            "it does not say what became of it"
        )
        #expect(try words(on: windows[2]).contains("Hub에더는없는자료라닫았습니다"), "it does not say why it is closed")
        try viewer(2).close(.view)
        #expect(try await app.eventually { !shows("트리.pdf", windows[2]) })
    }

    /// The window that shows another screen says it when "Hub의 자료" is back.
    @Test func aWindowElsewhereSaysItWhenTheDocumentWouldBeBack() async throws {
        let entry = try await entry()
        let one = try await window(at: .link)
        try viewer(0).view(entry)
        let (shown, host) = try drawn(0)
        defer { [one, shown].forEach { $0.isHidden = true } }
        #expect(try await app.eventually { shows("트리.pdf", shown) })
        host.rootView = Self.elsewhere
        #expect(try await app.eventually { !shows("트리.pdf", shown) })

        app.hub.purge("attachment", UITestHub.attachment)
        try pass()
        #expect(try await app.eventually { made[0]()?.state.open?.step == .purged })
        host.rootView = try AnyView(Drawn(viewer: viewer(0)))

        #expect(try await app.eventually { shows("트리.pdf", shown) })
        #expect(Self.pdf(in: shown) == nil)
    }

    @Test func aMoveToAnotherHubClosesEveryWindowAndItsStrokesWaitForTheUser() async throws {
        let (windows, target, player) = try await openInThree()
        defer { windows.forEach { $0.isHidden = true } }
        let lecture = services.lectures.detailScreen()
        lecture.open(session: UITestHub.session)
        #expect(try await app.eventually { lecture.detail?.recordings.isEmpty == false && !services.lectures.courses.isEmpty })
        #expect(try await app.eventually { !services.inbox.state.cards.isEmpty && !services.notes.notes.isEmpty })
        let cites = try #require(services.notes.notes.first { !$0.refs.isEmpty })
        let moves = services.notes.moves
        #expect(services.notes.offersEvidence(of: cites, since: moves))
        let another = "1c3e5a7b-9d1f-4b3d-8f5b-7d9f1b3d5f7b"
        app.hub.replace(by: another)
        let link = app.parts.link
        guard case .otherHub(let other) = try link.pair(
            hubURL: UITestHub.url, secret: UITestHub.secret, expectedHubID: nil, deviceName: "시험 iPad"
        ) else {
            Issue.record("the Hub is not another")
            return
        }

        // no pass runs by itself: after one every screen is read again, moved or not
        app.parts.schedule.wentToBackground()
        try await Task.detached { try link.confirm(other) }.value

        #expect(try await app.eventually { (0..<3).allSatisfy { made[$0]()?.state.open == nil } })
        #expect(player.rate == 0)
        #expect((0..<3).allSatisfy { made[$0]()?.ink == nil && made[$0]()?.document == nil && made[$0]()?.playback == nil })
        #expect(try await app.eventually { !shows("트리.pdf", windows[2]) })
        #expect(try await app.eventually { services.materials.shelf == .empty })
        #expect(try await app.eventually { lecture.detail == nil && services.lectures.courses.isEmpty }, "a lecture of the Hub before is offered")
        #expect(services.inbox.state.cards.isEmpty && services.notes.notes.isEmpty)
        #expect(!services.notes.offersEvidence(of: cites, since: moves), "the editor open on a note of the Hub before offers its evidence")
        #expect(try await app.eventually { (try? app.parts.ink.refused().map(\.page)) == [InkPage(target: target, number: 1)] })
        try pass()
        #expect(!app.hub.has("annotation_layer"), "the new Hub got what was drawn for the one before")
        #expect(try app.parts.ink.refused().count == 1)
    }

    /// A note another device deleted is still open here, and its documents are still of this Hub.
    @Test func theEditorOfANoteShowsItsEvidenceUntilAMoveToAnotherHub() async throws {
        services.notes.reload()
        #expect(try await app.eventually { services.notes.notes.contains { !$0.refs.isEmpty } })
        let note = try #require(services.notes.notes.first { !$0.refs.isEmpty })
        let (shown, _) = try app.show(AnyView(
            NoteEditorSheet(screen: services.notes, note: note, conflicted: nil) { _ in }
                .environmentObject(WindowText(routes: services.routes, announcer: services.announcer))
        ))
        defer { shown.isHidden = true }
        #expect(try await app.eventually(times: 3) { (try? words(on: shown))?.contains("근거") == true })

        app.hub.purge("item", note.id)
        try pass()
        #expect(try await app.eventually { !services.notes.notes.contains { $0.id == note.id } })
        let deleted = try words(on: shown)
        #expect(deleted.contains("본문") && deleted.contains("근거"), "\(deleted)")

        services.notes.hubMoved()
        #expect(try await app.eventually(times: 3) { (try? words(on: shown))?.contains("근거") == false })
        #expect(try words(on: shown).contains("본문"))
    }
}
