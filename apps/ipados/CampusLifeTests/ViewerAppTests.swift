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
        viewer.go(to: 2)
        #expect(try await app.eventually { viewer.state.open?.page == 2 && page() == 2 })
        viewer.ink?.write()
        #expect(try await isWriting(on: 3))
        try draw([Self.stroke(100)], untoldIn: #require(viewer.ink?.canvas))

        host.rootView = Self.elsewhere
        #expect(try await app.eventually { host.view.layoutIfNeeded(); return page() == nil && viewer.ink?.mode == .reading })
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
        let broken = try put(Data("no pdf".utf8))

        viewer.open(.page(blob: broken, page: 0), name: "깨진 자료.pdf")

        #expect(before.mode == .reading && before.canvas == nil)
        #expect(try await app.eventually { viewer.isUnreadable })
        #expect(try await app.eventually { host.view.layoutIfNeeded(); return Self.pdf(in: host.view) == nil }, "the PDF before is still shown")
        #expect(viewer.document == nil && viewer.ink !== before)
    }

    /// Keeps data as this iPad's own file and returns its sha256.
    private func put(_ data: Data) throws -> String {
        try BlobFiles(directory: app.directory.appending(path: "blobs", directoryHint: .isDirectory)).put(InputStream(data: data)).sha256
    }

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
        let recording = try put(UITestHub.recordingData(seconds: 60))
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
        let recording = try put(UITestHub.recordingData(seconds: 60))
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

    private func titles(_ window: UIWindow) -> [String] {
        func bars(in view: UIView) -> [UINavigationBar] {
            (view as? UINavigationBar).map { [$0] } ?? view.subviews.flatMap { bars(in: $0) }
        }
        window.layoutIfNeeded()
        return bars(in: window).map { $0.topItem?.title ?? "-" }
    }

    @Test func probeReminder() async throws {
        let entry = try await entry()
        let window = try await window(at: .materials)
        defer { window.isHidden = true }
        try await Task.sleep(for: .seconds(1))
        print("PROBE list \(titles(window))")
        app.presenter.tapped("reminder:\(UITestHub.task):1772496000000")
        try await Task.sleep(for: .seconds(2))
        print("PROBE reminder over the list \(titles(window)) waiting \(String(describing: services.routes.route.waiting))")
        window.isHidden = true
        let second = try await self.window(at: .materials)
        defer { second.isHidden = true }
        try viewer(1).view(entry)
        try await Task.sleep(for: .seconds(2))
        print("PROBE document \(titles(second)) presented \(second.rootViewController?.presentedViewController != nil)")
        app.presenter.tapped("reminder:\(UITestHub.task):1772496000000")
        try await Task.sleep(for: .seconds(3))
        print("PROBE reminder over the document \(titles(second)) presented \(second.rootViewController?.presentedViewController != nil) waiting \(String(describing: services.routes.route.waiting)) open \(try viewer(1).state.open != nil)")
        try viewer(1).close(.view)
        try await Task.sleep(for: .seconds(2))
        print("PROBE closed \(titles(second))")
    }

    @Test(arguments: [0, 1500]) func probeRates(rest: Int) async throws {
        await LecturesAppTests.mediaWarmUp.value
        let recording = try put(UITestHub.recordingData(seconds: 60))
        let windows = [try await window(at: .link), try await window(at: .link)]
        defer { windows.forEach { $0.isHidden = true } }
        let one = try await openRecording(recording, in: 0)
        let other = try await openRecording(recording, in: 1)
        let start = Date()
        let names = [ObjectIdentifier(one): "one", ObjectIdentifier(other): "other"]
        let token = NotificationCenter.default.addObserver(forName: AVPlayer.rateDidChangeNotification, object: nil, queue: nil) { note in
            let id = (note.object as? AVPlayer).map { ObjectIdentifier($0) }
            let reason = note.userInfo?[AVPlayer.rateDidChangeReasonKey] as? AVPlayer.RateDidChangeReason
            let main = Thread.isMainThread
            let at = Int(Date().timeIntervalSince(start) * 1000)
            let name = id.flatMap { names[$0] } ?? "?"
            print("PROBE \(rest) \(at)ms \(name) reason \(reason?.rawValue ?? "-") main \(main)")
        }
        defer { NotificationCenter.default.removeObserver(token) }
        func say(_ what: String) {
            let at = Int(Date().timeIntervalSince(start) * 1000)
            print("PROBE \(rest) \(at)ms \(what): one \(one.rate) \(one.timeControlStatus.rawValue) other \(other.rate) \(other.timeControlStatus.rawValue)")
        }
        try viewer(0).playback?.play(from: 0)
        say("one played")
        try await Task.sleep(for: .milliseconds(rest))
        other.play()
        say("other played")
        for _ in 0..<20 {
            try await Task.sleep(for: .milliseconds(100))
            say("then")
        }
    }

    // MARK: a window that is closed

    private func close(_ window: UIWindow) {
        window.rootViewController = nil
        window.isHidden = true
    }

    @Test func aClosedWindowIsLetGoOfAndItsSoundStops() async throws {
        await LecturesAppTests.mediaWarmUp.value
        let recording = try put(UITestHub.recordingData(seconds: 60))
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
}
