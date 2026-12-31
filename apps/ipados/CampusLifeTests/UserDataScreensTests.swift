import CampusLifeKit
import Combine
import Foundation
import SwiftUI
import Testing
import UIKit
import Wire

@testable import CampusLife

/// The screens of notes, conflicts and the rejected list: what they show after a reload and what they say after an
/// action, with the store's work run at once on the test's thread.
@MainActor
final class UserDataScreensTests {
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
    static let anotherHub = "1c3e5a7b-9d1f-4b3d-8f5b-7d9f1b3d5f7b"

    /// The store's work that waits until the test runs it.
    final class Held: @unchecked Sendable {
        var jobs: [@Sendable () -> Void] = []
    }

    /// Counts the work that went through it.
    final class Gate: StoreGate, @unchecked Sendable {
        private let lock = NSLock()
        private var count = 0

        var passes: Int {
            lock.lock()
            defer { lock.unlock() }
            return count
        }

        func betweenPasses<T>(_ body: () throws -> T) throws -> T {
            lock.lock()
            count += 1
            lock.unlock()
            return try body()
        }
    }

    let root: URL
    let db: StoreDatabase
    let files: BlobFiles
    let copies: HubCopies
    let sync: SyncStore
    let gate: Gate
    let work: StoreWork
    let clock: AgendaAppTests.SetClock
    let told = AgendaAppTests.Told()
    var rev: Int64 = 0

    init() throws {
        let root = FileManager.default.temporaryDirectory.appending(path: "screens-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let db = try StoreDatabase(path: root.appending(path: "store.db").path)
        let clock = try AgendaAppTests.SetClock("2026-03-02T01:00:00.000Z")
        let files = BlobFiles(directory: root.appending(path: "blobs", directoryHint: .isDirectory))
        let copies = HubCopies(directory: root.appending(path: "copies", directoryHint: .isDirectory), now: { 0 })
        let sync = SyncStore(
            db: db, files: files, copies: copies,
            deviceID: { nil },
            now: { clock.now }
        )
        try sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
        let gate = Gate()
        self.root = root
        self.db = db
        self.files = files
        self.copies = copies
        self.sync = sync
        self.gate = gate
        self.clock = clock
        work = StoreWork(gate: gate, run: { $0() })
    }

    deinit {
        try? FileManager.default.removeItem(at: root)
    }

    @Test func aNoteMadeInTheEditorShowsInTheListAndClosesTheEditor() throws {
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: work)
        let window = screen.window()
        window.startNew()
        window.type(title: "트리 정리")
        window.type(body: "본문")

        window.save()

        #expect(window.state.editor == nil)
        #expect(screen.notes.map(\.title) == ["트리 정리"])
        #expect(gate.passes >= 2)
    }

    /// Another device deleted the note for good while its text was typed: the store takes no edit of it.
    @Test func aSaveThatFailsLeavesTheTextInTheEditor() throws {
        try pullNote("트리")
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: work)
        screen.reload()
        let window = screen.window(), note = try #require(screen.notes.first)
        window.open(note)
        window.type(body: "고친 본문")
        rev += 1
        try pull(Change(entity: .item, id: note.id, rev: rev, deleted: true))

        window.save()

        #expect(screen.failure != nil)
        #expect(window.state.editor?.body == "고친 본문" && window.state.editor?.canSave == true)
        #expect(!window.leave(by: .close) && window.state.asking == .close)
    }

    /// The window goes there itself: the editor that asked is gone.
    @Test func theWayAskedForDuringASaveIsToldOnceItIsStored() throws {
        try pullNote("트리")
        let held = Held()
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: StoreWork(gate: gate, run: { held.jobs.append($0) }))
        screen.reload()
        held.jobs.removeFirst()()
        let window = screen.window()
        window.open(try #require(screen.notes.first))
        window.type(body: "고친 본문")
        var ways: [NotesWindow.Exit] = []
        window.save { ways.append($0) }
        #expect(!window.leave(by: .lecture("session")) && ways.isEmpty)

        held.jobs.removeFirst()()

        #expect(ways == [.lecture("session")] && window.state.editor == nil && window.state.asking == nil)
    }

    @Test func whatIsTypedInOneWindowIsNotInAnother() throws {
        try pullNote("트리")
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: work)
        screen.reload()
        let one = screen.window(), other = screen.window(), note = try #require(screen.notes.first)
        one.open(note)
        other.open(note)
        one.type(body: "한 창의 글")
        other.type(body: "다른 창의 글")

        #expect(one.state.editor?.body == "한 창의 글" && other.state.editor?.body == "다른 창의 글")
        one.save()
        #expect(one.state.editor == nil && other.state.editor?.body == "다른 창의 글")
    }

    /// Only a move after the editor opened takes its evidence away, and one opened after that shows its own.
    @Test func anEditorOpenedAfterAMoveToAnotherHubShowsItsEvidence() throws {
        try pullNote("트리", refs: [.object(["key": .string("1"), "locators": .array([
            .object(["kind": .string("pdf_page"), "blob": .string(String(repeating: "ab", count: 32)), "page": .integer(2)]),
        ])])])
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: work)
        screen.reload()
        let window = screen.window(), note = try #require(screen.notes.first)
        window.open(note)
        #expect(window.offersEvidence)

        screen.hubMoved()
        #expect(!window.offersEvidence)

        window.leave(by: .close)
        window.open(note)
        #expect(window.offersEvidence)
    }

    /// It is the user's own and goes to the new Hub, as all that is unsent does.
    @Test func aNoteMadeHereAndNotSentStaysListedAfterAMoveToAnotherHub() throws {
        try pullNote("이전 Hub의 노트")
        let made = try note()
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: work)
        screen.reload()
        #expect(screen.notes.count == 2)

        screen.hubMoved()

        #expect(screen.notes.map(\.id) == [made.id])
        try sync.changeHub()
        screen.reload()
        #expect(screen.notes.map(\.id) == [made.id])
    }

    /// It was read off the main thread before the move, and what it read lands after.
    @Test func aReadOfTheNotesBeforeAMoveShowsNothingAndTheyAreReadAgain() async throws {
        try pullNote("이전 Hub의 노트")
        let made = try note()
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: StoreWork(gate: gate, run: { job in
            let isRead = DispatchSemaphore(value: 0)
            let reader = Thread { job(); isRead.signal() }
            reader.qualityOfService = .userInteractive
            reader.start()
            isRead.wait()
        }))
        var seen: [String] = []
        let following = screen.$notes.sink { seen += $0.map(\.id) }
        defer { following.cancel() }
        screen.reload()
        try sync.changeHub()
        screen.hubMoved()
        #expect(gate.passes == 1 && seen.isEmpty)

        for _ in 0..<200 where screen.notes.isEmpty { try await Task.sleep(for: .milliseconds(50)) }

        #expect(screen.notes.map(\.id) == [made.id], "the notes are left unread")
        #expect(seen == [made.id] && gate.passes == 2)
    }

    /// Reads wait for the store side by side, so the one begun before the move may be the last to end.
    @Test func aReadOfTheNotesBeforeAMoveTakesNothingOfTheNewHubAway() throws {
        try pullNote("이전 Hub의 노트")
        let held = Held()
        let screen = NotesScreen(notes: Notes(data: UserData(db: db)), work: StoreWork(gate: gate, run: { held.jobs.append($0) }))
        screen.reload()
        try sync.changeHub()
        screen.hubMoved()
        rev = 0
        try sync.knowHub(hubID: Self.anotherHub, epoch: Self.epoch)
        try pullNote("새 Hub의 노트", hub: Self.anotherHub)
        screen.reload()
        try #require(held.jobs.count == 2)

        held.jobs.remove(at: 1)()
        #expect(screen.notes.map(\.title) == ["새 Hub의 노트"])
        while !held.jobs.isEmpty {
            held.jobs.removeFirst()()
            #expect(screen.notes.map(\.title) == ["새 Hub의 노트"])
        }
    }

    @Test func aResolveThatQueuedClosesAndOneThatWouldBreakSaysWhichRule() throws {
        let screen = ConflictsScreen(conflicts: Conflicts(db: db), work: work)
        let live = try cachedEvent(trashed: false)
        let trashed = try cachedEvent(trashed: true)
        try pullRecord(live)
        try pullRecord(trashed)
        screen.reload()
        #expect(screen.records.count == 2)

        var queued: [Bool] = []
        for record in screen.records {
            let choices = Dictionary(uniqueKeysWithValues: record.units.map { ($0.unit, Conflicts.Choice.submitted) })
            screen.resolve(record, choices: choices) { queued.append($0) }
        }

        #expect(queued.count == 2)
        #expect(queued.filter { $0 }.count == 1)
        #expect(screen.notice == .wouldBreak([.endsNeedStart]))
        #expect(screen.records.map(\.state).sorted { "\($0)" < "\($1)" } == [.open, .sending])
    }

    @Test func takingAValueForATargetGoneSinceTheSheetOpenedSaysTheTargetIsGone() throws {
        let screen = ConflictsScreen(conflicts: Conflicts(db: db), work: work)
        let id = try cachedEvent(trashed: false)
        try pullRecord(id)
        screen.reload()
        let record = try #require(screen.records.first)
        rev += 1
        try pull(Change(entity: .item, id: id, rev: rev, deleted: true))

        var queued: [Bool] = []
        let choices = Dictionary(uniqueKeysWithValues: record.units.map { ($0.unit, Conflicts.Choice.submitted) })
        screen.resolve(record, choices: choices) { queued.append($0) }

        #expect(queued == [false])
        #expect(screen.notice == .gone)
        #expect(try sync.nextBatch().isEmpty)
    }

    @Test func aRefusedWriteIsListedAndDroppedFromTheScreen() throws {
        let data = UserData(db: db)
        _ = try data.create(ItemData(kind: .course, title: "자료구조", fields: [:]))
        let sent = try #require(try sync.nextBatch().first)
        try sync.onResults([MutationResult(mutationID: sent.mutationID, result: .rejected, reason: .schema)])
        let screen = rejectedScreen()
        screen.reload()
        let entry = try #require(screen.entries.first)
        #expect(entry.refusal == .reason(.schema))

        screen.discard(entry)

        #expect(screen.entries.isEmpty)
        #expect(screen.notDropped == nil)
        #expect(told.texts.isEmpty)
    }

    static let sentAgain = "그 사이 Hub로 다시 보낸 변경이라 버리지 않았습니다."
    static let refusedAnew = "그 사이 이 변경이 달라져 버리지 않았습니다."

    /// Its target came back while the user was asked: the link went to the Hub again, and the screen does not let them think
    /// that it was dropped (#253). It has no row to say so in, and once it has one again, that is another refusal.
    @Test func aLinkSentAgainWhileItWasAskedIsSaidNotToBeDropped() throws {
        let (screen, asked, item) = try refusedLink()
        let refused = RejectedView.when(answeredAtMs: try #require(asked.answeredAtMs))
        #expect(RejectedView.question(asked) == "연결 만들기 · \(refused)\n버리지 않으면, 이어 줄 대상이 Hub에 돌아올 때 저절로 다시 보냅니다.")
        try itComesBack(item)

        screen.discard(asked)

        #expect(screen.notDropped == RejectedScreen.NotDropped(seq: asked.seq, text: Self.sentAgain, hasRow: false))
        #expect(told.texts == [Self.sentAgain])
        #expect(screen.entries.isEmpty)
        #expect(try sync.nextBatch().count == 1)

        try refuseTheRest(.deleted)
        screen.reload()

        #expect(screen.entries.map(\.seq) == [asked.seq])
        #expect(screen.notDropped == nil)
    }

    /// Sent again and refused anew, it has its row, which says so until the user leaves the screen.
    @Test func aLinkRefusedAnewWhileItWasAskedSaysInItsRowThatItWasNotDropped() throws {
        let (screen, asked, item) = try refusedLink()
        try itComesBack(item)
        try refuseTheRest(.deleted)

        screen.discard(asked)

        #expect(screen.notDropped == RejectedScreen.NotDropped(seq: asked.seq, text: Self.refusedAnew, hasRow: true))
        #expect(told.texts == [Self.refusedAnew])
        screen.reload()
        #expect(screen.notDropped != nil)
        let now = try #require(screen.entries.first)
        let refused = RejectedView.when(answeredAtMs: try #require(now.answeredAtMs))
        #expect(RejectedView.question(now) == "연결 만들기 · \(refused)")

        screen.seen()
        #expect(screen.notDropped == nil)
        screen.discard(now)
        #expect(screen.entries.isEmpty)
    }

    @Test func aDropOfAnotherRowTakesAwayWhatWasSaidOfTheLast() throws {
        let (screen, asked, item) = try refusedLink()
        _ = try UserData(db: db).create(ItemData(kind: .course, title: "자료구조", fields: [:]))
        try refuseTheRest(.schema)
        try itComesBack(item)
        screen.discard(asked)
        #expect(screen.notDropped != nil)

        screen.discard(try #require(screen.entries.first))

        #expect(screen.notDropped == nil)
        #expect(screen.entries.isEmpty)
    }

    @Test func aDropThatTheStoreCannotDoIsSaidInItsRowEachTime() throws {
        let (screen, asked, _) = try refusedLink()
        let store = try SQLiteConnection(path: root.appending(path: "store.db").path)
        try store.execute(script: "CREATE TRIGGER stuck BEFORE DELETE ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'stuck'); END;")

        screen.discard(asked)
        screen.discard(asked)

        let left = try #require(screen.notDropped)
        #expect(left.hasRow && left.seq == asked.seq)
        #expect(left.text.hasPrefix("버리지 못했습니다. ") && left.text.contains("stuck"), "\(left.text)")
        #expect(told.texts == [left.text, left.text])
        #expect(screen.entries == [asked])

        try store.execute(script: "DROP TRIGGER stuck;")
        screen.discard(asked)
        #expect(screen.notDropped == nil)
        #expect(screen.entries.isEmpty)
    }

    // MARK: refused handwriting (#17)

    @Test func refusedHandwritingIsNamedByItsPageAndAskedAboutAsWhatIsLost() throws {
        try refusedHandwriting(on: String(repeating: "a", count: 64))
        let screen = rejectedScreen()
        screen.reload()

        let entry = try #require(screen.entries.first)
        #expect(RejectedView.what(entry) == "필기 · 2쪽")
        #expect(RejectedView.question(entry).contains("버리면 되찾을 수 없습니다"))
        #expect(!RejectedView.question(entry).contains("layer.save"))

        screen.saveAgain(entry)
        #expect(screen.entries.isEmpty && screen.notDropped == nil)
        #expect(try sync.nextBatch().count == 1)
    }

    @Test func refusedHandwritingThatCannotBeSavedAgainSaysSoInItsRow() throws {
        try refusedHandwriting(on: String(repeating: "a", count: 64))
        let screen = rejectedScreen()
        screen.reload()
        let entry = try #require(screen.entries.first)
        try FileManager.default.removeItem(at: files.file(try #require(entry.ink).strokes))

        screen.saveAgain(entry)

        #expect(screen.notDropped?.text.hasPrefix("다시 저장하지 못했습니다. ") == true)
        #expect(screen.entries.first?.ink?.isSavable == false)
    }

    /// The canvas may hold the refused strokes: they would be in two layers.
    @Test func refusedHandwritingStaysWhileItsPageIsWrittenOnAndSaysSo() throws {
        let pdf = String(repeating: "a", count: 64)
        try refusedHandwriting(on: pdf)
        let screen = rejectedScreen()
        screen.reload()
        let entry = try #require(screen.entries.first)
        let writing = ink.write(on: InkPage(target: pdf, number: 2))

        screen.saveAgain(entry)

        #expect(screen.notDropped?.text == "다시 저장하지 못했습니다. \(RejectedScreen.isWrittenOn)" && screen.notDropped?.hasRow == true)
        #expect(try screen.entries.count == 1 && sync.nextBatch().isEmpty)
        withExtendedLifetime(writing) {}
    }

    @Test func handwritingThatDoesNotReadIsCountedOnTheList() throws {
        let folder = files.directory.appending(path: "written/1-damaged", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let screen = rejectedScreen()

        screen.reload()

        #expect(screen.unreadableInk == 1 && screen.entries.isEmpty)
        #expect(RejectedView.unreadable(1).contains("1개"))
    }

    @Test func aListReadAgainNoLongerSaysThatItCouldNotBeRead() throws {
        let (screen, asked, _) = try refusedLink()
        let store = try SQLiteConnection(path: root.appending(path: "store.db").path)
        try store.execute(script: "ALTER TABLE mutation_outbox RENAME TO away;")
        screen.reload()
        #expect(screen.failure != nil)

        try store.execute(script: "ALTER TABLE away RENAME TO mutation_outbox;")
        screen.reload()

        #expect(screen.failure == nil)
        #expect(screen.entries == [asked])
    }

    /// Far down a long list, the user is brought to where it is said: the head once the row is gone, and the row, which a new
    /// refusal has made the first. It is said until the user leaves the screen.
    @Test(arguments: [false, true]) func theListGoesToWhatIsSaidOfALinkThatWasNotDropped(refusedAnew: Bool) async throws {
        let (screen, asked, item) = try refusedLink()
        let data = UserData(db: db)
        for number in 0..<60 { _ = try data.create(ItemData(kind: .course, title: "과목 \(number)", fields: [:])) }
        try clock.set("2026-03-02T01:01:00.000Z")
        try refuseTheRest(.schema)
        screen.reload()
        #expect(screen.entries.last == asked)
        let app = try AgendaAppTests()
        let view = RejectedView(screen: screen, notes: [], records: [], toConflict: { _ in }, toNote: { _ in })
        let (window, host) = try app.show(AnyView(view))
        defer { window.isHidden = true }
        var shown: UICollectionView?
        #expect(try await app.eventually {
            host.view.layoutIfNeeded()
            shown = Self.list(in: host.view)
            return shown.map { $0.contentSize.height > $0.bounds.height * 1.5 } == true
        })
        let list = try #require(shown)
        let first = IndexPath(item: 0, section: 0)
        list.scrollToItem(at: IndexPath(item: 60, section: 0), at: .bottom, animated: false)
        #expect(try await app.eventually { !list.indexPathsForVisibleItems.isEmpty && !list.indexPathsForVisibleItems.contains(first) })

        try itComesBack(item)
        try clock.set("2026-03-02T01:02:00.000Z")
        if refusedAnew { try refuseTheRest(.deleted) }
        screen.discard(asked)

        #expect(screen.notDropped?.hasRow == refusedAnew)
        #expect(try await app.eventually { list.indexPathsForVisibleItems.contains(first) }, "\(list.contentOffset)")

        host.rootView = AnyView(EmptyView())
        #expect(try await app.eventually { screen.notDropped == nil }, "what was seen and left is said again")
    }

    static func list(in view: UIView) -> UICollectionView? {
        if let list = view as? UICollectionView { return list }
        return view.subviews.lazy.compactMap { Self.list(in: $0) }.first
    }

    var ink: Handwriting {
        let copies = HubCopies(directory: root.appending(path: "copies", directoryHint: .isDirectory), now: { 0 })
        return Handwriting(db: db, files: files, copies: copies, deviceID: { nil })
    }

    /// Handwriting on page 2 of the PDF pdf that the Hub refused.
    func refusedHandwriting(on pdf: String) throws {
        let strokes = Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: [
            Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: 0.5, y: 0.5)]),
        ])
        _ = try ink.save(strokes, drawing: Data("drawing".utf8), on: InkPage(target: pdf, number: 2), from: nil)
        for blob in try sync.uploads() {
            try sync.onUpload(sha256: blob.sha256, event: .sessionOpened)
            try sync.onUpload(sha256: blob.sha256, event: .hubHasBlob)
        }
        let sent = try sync.nextBatch()
        try sync.onResults(sent.map { MutationResult(mutationID: $0.mutationID, result: .rejected, reason: .schema) })
    }

    func rejectedScreen() -> RejectedScreen {
        RejectedScreen(rejected: Rejected(db: db, ink: ink), work: work, announcer: Announcer(post: { [told] in told.tell($0) }))
    }

    /// The link from an Item to the record it was made of, refused as the Hub does not have the Item, which is returned.
    func refusedLink() throws -> (RejectedScreen, Rejected.Entry, String) {
        let capture = "6d1f0a52-7c3e-4b8f-9a21-5e4d3c2b1a03"
        try pull(Change(entity: .capture, id: capture, rev: 1, deleted: false, data: [
            "id": .string(capture), "device_id": .string("6f1e2d3c-4b5a-4968-8776-5e4d3c2b1a09"),
            "created_at": .string("2026-03-02T00:30:00.000Z"), "origin": .object(["type": .string("manual")]),
        ]))
        let item = try #require(try Review(db: db, files: files, copies: copies).makeItem(captureID: capture, title: "스터디룸", kind: .note))
        let sent = try sync.nextBatch()
        try #require(sent.count == 2)
        try sync.onResults([
            MutationResult(mutationID: sent[0].mutationID, result: .applied),
            MutationResult(mutationID: sent[1].mutationID, result: .rejected, reason: .linkTargetMissing),
        ])
        let screen = rejectedScreen()
        screen.reload()
        let entry = try #require(screen.entries.first)
        #expect(entry.waits)
        return (screen, entry, item)
    }

    /// The Item is on the Hub again, and what waited for it goes again.
    func itComesBack(_ item: String) throws {
        rev = 2
        try pull(Change(entity: .item, id: item, rev: 2, deleted: false, data: [
            "id": .string(item), "kind": .string("note"), "schema_version": .integer(1), "title": .string("스터디룸"),
            "fields": .object([:]), "rev": .integer(2),
        ]))
    }

    func refuseTheRest(_ reason: RejectReason) throws {
        while case let sent = try sync.nextBatch(), !sent.isEmpty {
            try sync.onResults(sent.map { MutationResult(mutationID: $0.mutationID, result: .rejected, reason: reason) })
        }
    }

    @Test func storeWorkRunsBetweenPassesOffTheMainThreadAndAnswersOnIt() async throws {
        let background = StoreWork(gate: gate, run: { DispatchQueue.global().async(execute: $0) })

        let answered: (Bool, Bool) = await withCheckedContinuation { continuation in
            background.perform({ Thread.isMainThread }, then: { result in
                continuation.resume(returning: ((try? result.get()) == false, Thread.isMainThread))
            })
        }

        #expect(answered.0)
        #expect(answered.1)
        #expect(gate.passes == 1)
    }

    @Test func theAnswerTimeShowsInTheDisplayZoneWhateverTheDevicesZone() throws {
        let losAngeles = try #require(TimeZone(identifier: "America/Los_Angeles"))

        let when = RejectedView.when(answeredAtMs: 1_772_413_200_000, device: losAngeles)

        #expect(when.contains("10:00"))
        #expect(when.contains("Mar 2"))
    }

    @Test func aRefusedResolveLeadsToItsRecordOnlyWhileItIsOpen() {
        #expect(RejectedView.way(entity: "conflict_record", entityID: "r", notes: [], records: ["r"]) == .conflict("r"))
        #expect(RejectedView.way(entity: "conflict_record", entityID: "r", notes: [], records: ["other"]) == nil)
        #expect(RejectedView.way(entity: "item", entityID: "n", notes: ["n"], records: []) == .note("n"))
        #expect(RejectedView.way(entity: "item", entityID: "n", notes: [], records: []) == nil)
    }

    // MARK: helpers

    func note() throws -> Notes.Note {
        let notes = Notes(data: UserData(db: db))
        let id = try notes.create(title: "트리 정리", body: "본문")
        return try #require(try notes.list().first { $0.id == id })
    }

    func cachedEvent(trashed: Bool) throws -> String {
        let id = UUID().uuidString.lowercased()
        rev += 1
        var row: [String: JSONValue] = [
            "id": .string(id), "kind": .string("event"), "schema_version": .integer(1), "title": .string("박람회"),
            "fields": .object([:]), "rev": .integer(rev),
            "starts_at": .string("2026-03-02T01:00:00.000Z"), "ends_at": .string("2026-03-02T02:00:00.000Z"),
        ]
        if trashed { row["deleted_at"] = .string("2026-03-01T00:00:00.000Z") }
        try pull(Change(entity: .item, id: id, rev: rev, deleted: false, data: row))
        return id
    }

    func pullRecord(_ id: String) throws {
        rev += 1
        let record = UUID().uuidString.lowercased()
        try pull(Change(entity: .conflictRecord, id: record, rev: rev, deleted: false, data: [
            "id": .string(record), "entity_ref": .string("item:\(id)"),
            "set": .object(["starts_at": .object(["from": .string("2026-03-02T01:00:00.000Z"), "to": .null])]),
        ]))
    }

    func pullNote(_ title: String, refs: [JSONValue] = [], hub: String = UserDataScreensTests.hub) throws {
        rev += 1
        let id = UUID().uuidString.lowercased()
        try pull(Change(entity: .item, id: id, rev: rev, deleted: false, data: [
            "id": .string(id), "kind": .string("note"), "schema_version": .integer(1), "title": .string(title),
            "fields": .object(refs.isEmpty ? [:] : ["refs": .array(refs)]), "rev": .integer(rev),
        ]), hub: hub)
    }

    func pull(_ changes: Change..., hub: String = UserDataScreensTests.hub) throws {
        try sync.beginPull()
        let page = ChangesPage(hubID: hub, epoch: Self.epoch, changes: changes, nextSince: rev, hasMore: false)
        try sync.applyPage(try ReceivedPage(try WireJSON.encode(page)))
    }
}
