import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The open the user started, case for case with Android's MaterialsModelTest where the iPad has the same screen: what
/// is fetched for viewing and for saving, the large-file question, the reasons, a close, and a copy gone under the viewer.
struct MaterialsModelTests {
    typealias Opened = MaterialFiles.Opened
    typealias Step = MaterialsModel.Step

    static let original = String(repeating: "1", count: 64)
    static let rendition = String(repeating: "3", count: 64)

    /// The opens a model asked for, and what each answers.
    final class Opens: @unchecked Sendable {
        let lock = NSLock()
        var asked: [(sha256: String, large: Bool)] = []
        var answers: [[Opened]] = []
        var stoppedSeen: [Bool] = []

        func open(_ sha256: String, _ large: Bool, _ stopped: () -> Bool, _ progress: (Opened) -> Void) throws -> Opened {
            lock.lock()
            asked.append((sha256, large))
            let steps = answers.isEmpty ? [Opened.ready(URL(fileURLWithPath: "/copies/\(sha256)"))] : answers.removeFirst()
            lock.unlock()
            for step in steps.dropLast() {
                progress(step)
            }
            lock.lock()
            stoppedSeen.append(stopped())
            lock.unlock()
            return steps.last!
        }
    }

    static func entry(_ material: Material, name: String = "4주차 트리.pptx") throws -> MaterialShelf.Entry {
        let attachment = try WireJSON.decode(Attachment.self, from: Data("""
            {"id": "00000000-0000-4000-8000-000000000021", "capture_id": "00000000-0000-4000-8000-000000000011",
             "blob_sha256": "\(original)", "role": "file", "original_filename": "\(name)", "cloud_policy": "local_only"}
            """.utf8))
        return MaterialShelf.Entry(attachment: attachment, createdAt: nil, material: material, sessions: [])
    }

    let opens = Opens()

    func model(run: @escaping (@escaping @Sendable () -> Void) -> Void = { $0() }) -> MaterialsModel {
        let opens = opens
        return MaterialsModel(open: { try opens.open($0, $1, $2, $3) }, run: run)
    }

    static func file(_ sha256: String) -> URL {
        URL(fileURLWithPath: "/copies/\(sha256)")
    }

    @Test func viewingARenditionEntryFetchesTheRenditionAndShowsIt() throws {
        let model = model()
        opens.answers = [[.progress(bytes: 0, of: 10), .progress(bytes: 10, of: 10), .ready(Self.file(Self.rendition))]]
        let box = Box<[Step]>([])
        model.changed = { session in if let step = session?.step { box.value.append(step) } }

        model.view(try Self.entry(.rendition(artifact: [:], blob: Self.rendition)))
        let seen = box.value

        #expect(opens.asked.map(\.sha256) == [Self.rendition])
        #expect(seen.first == .fetching(bytes: nil, of: nil))
        #expect(seen.contains(.fetching(bytes: 10, of: 10)))
        #expect(model.session?.step == .showing(Self.file(Self.rendition), attempt: 1))
        #expect(model.session?.page == 0)
    }

    @Test func viewingAPdfFetchesTheOriginalItself() throws {
        let model = model()

        model.view(try Self.entry(.original(blob: Self.original), name: "4주차.pdf"))

        #expect(opens.asked.map(\.sha256) == [Self.original])
        #expect(model.session?.step == .showing(Self.file(Self.original), attempt: 1))
    }

    @Test func anEntryThatOpensNothingStartsNoOpen() throws {
        let model = model()

        for material in [Material.identifying, .noRendition, .unsupported] {
            model.view(try Self.entry(material))
        }

        #expect(opens.asked.isEmpty)
        #expect(model.session == nil)
    }

    @Test func aLargeBlobAsksAndOnlyTheYesFetchesIt() throws {
        let model = model()
        opens.answers = [[.large(bytes: 60_000_000)]]
        model.view(try Self.entry(.rendition(artifact: [:], blob: Self.rendition)))
        #expect(model.session?.step == .large(bytes: 60_000_000))

        model.fetchLarge()

        #expect(opens.asked.map(\.large) == [false, true])
        #expect(model.session?.step == .showing(Self.file(Self.rendition), attempt: 1))
    }

    @Test func anUnavailableBlobSaysWhyAndARetryOpensAgain() throws {
        let model = model()
        opens.answers = [[.unavailable(.offline)]]
        model.view(try Self.entry(.original(blob: Self.original)))
        #expect(model.session?.step == .unavailable(.offline))

        model.retry()

        #expect(opens.asked.count == 2)
        #expect(model.session?.step == .showing(Self.file(Self.original), attempt: 1))
    }

    @Test func aCitedPageOpensTheCitedBlobItselfAtThatPage() {
        let model = model()

        model.cite(blob: Self.rendition, name: "4주차 트리.pptx", page: 4)

        #expect(opens.asked.map(\.sha256) == [Self.rendition])
        #expect(model.session?.page == 4)
        #expect(model.session?.subject == .cited(blob: Self.rendition, name: "4주차 트리.pptx"))
        #expect(model.session?.step == .showing(Self.file(Self.rendition), attempt: 1))
    }

    @Test func theViewerTurningAPageIsKeptWithTheOpen() throws {
        let model = model()
        model.view(try Self.entry(.original(blob: Self.original)))

        model.turned(page: 7)

        #expect(model.session?.page == 7)
    }

    @Test func savingFetchesTheOriginalEvenOfAFileThatViewsItsRendition() throws {
        let model = model()

        model.export(.shelved(try Self.entry(.rendition(artifact: [:], blob: Self.rendition))))

        #expect(opens.asked.map(\.sha256) == [Self.original])
        #expect(model.session?.step == .choosing(Self.file(Self.original)))
    }

    @Test func aCloseStopsTheOpenAndWhatItSaysAfterIsDropped() throws {
        let later = Box<[@Sendable () -> Void]>([])
        let model = model(run: { work in later.value.append(work) })
        model.view(try Self.entry(.original(blob: Self.original)))

        model.close()
        for work in later.value {
            work()
        }

        #expect(model.session == nil)
        #expect(opens.stoppedSeen == [true])
    }

    @Test func aCopyTheViewerFoundGoneIsFetchedAgainOnceThenToldAsCleared() throws {
        let model = model()
        model.view(try Self.entry(.original(blob: Self.original)))

        model.lost()
        #expect(opens.asked.count == 2)
        #expect(model.session?.step == .showing(Self.file(Self.original), attempt: 2))

        model.lost()
        #expect(opens.asked.count == 2)
        #expect(model.session?.step == .unavailable(.cleared))
    }

    @Test func anOpenAnotherReplacedShowsNothingInTheNewOneEvenWhenItEndsLast() throws {
        let later = Box<[@Sendable () -> Void]>([])
        let model = model(run: { work in later.value.append(work) })
        model.view(try Self.entry(.rendition(artifact: [:], blob: Self.rendition)))
        model.cite(blob: Self.original, name: "강의.pdf", page: 2)
        try #require(later.value.count == 2)

        later.value[1]()
        later.value[0]()

        #expect(model.session?.subject == .cited(blob: Self.original, name: "강의.pdf"))
        #expect(model.session?.step == .showing(Self.file(Self.original), attempt: 1))
        #expect(model.session?.page == 2)
    }
}
