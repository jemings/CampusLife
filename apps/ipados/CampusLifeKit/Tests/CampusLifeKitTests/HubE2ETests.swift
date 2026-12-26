import Foundation
import Testing
import Wire

@testable import CampusLifeKit

private let e2eHubURL = ProcessInfo.processInfo.environment["CAMPUSLIFE_E2E_URL"].flatMap { URL(string: $0) }

/// Decision 9: the Swift sync engine against a Hub that services/agent/e2e/hub_session.py serves on 127.0.0.1, so the
/// Hub judges every request this client makes. It runs only under that script, which sets the variables read here.
@Suite(.enabled(if: e2eHubURL != nil, "runs under services/agent/e2e/hub_session.py"))
struct HubE2ETests {
    static let hubURL = e2eHubURL
    static let offerFile = ProcessInfo.processInfo.environment["CAMPUSLIFE_E2E_OFFER"]
    static let appVersion = "0.1.0"
    static let staleEpoch = "3f2c1b0a-9e8d-4c7b-a6f5-e4d3c2b1a090"
    /// The Hub's 8 MiB chunk and a thousand bytes more: two chunks.
    static let large = 8 * 1024 * 1024 + 1000

    /// One pairing secret pairs once, so this is one walk: pair, upload across a cut, commit once, read it back, follow
    /// a restored Hub's 409 and send again, and take a reissued token.
    @Test func anIPadPairsUploadsAcrossACutFollowsARestoredHubAndSendsAgain() throws {
        let url = try #require(Self.hubURL)
        let offer = try WireJSON.decode(PairingOffer.self, from: Data(contentsOf: URL(fileURLWithPath: try #require(Self.offerFile))))
        let transport = URLSessionTransport()
        let paired = try Pairing().pair(
            hubURL: url,
            request: PairRequest(secret: offer.secret, platform: .ipados, deviceName: "e2e iPad", appVersion: Self.appVersion),
            expectedHubID: offer.hubID
        )
        let store = try StoreFixture()
        store.clock.now = try Instant(millisecondsSinceEpoch: Int64(Date().timeIntervalSince1970 * 1000))
        let course = try store.items.create(store.course("자료구조"))
        let capture = try store.captures.open(origin: Origin(type: .camera))
        let largeBytes = Data((0..<Self.large).map { UInt8($0 % 251) })
        _ = try store.captures.addFile(captureID: capture, source: InputStream(data: largeBytes), file: StoreFixture.photo)
        _ = try store.captures.addFile(captureID: capture, source: InputStream(data: Data("칠판 사진 한 장".utf8)), file: StoreFixture.photo)
        try store.captures.seal(captureID: capture)
        let shas = try store.sync.uploads().map(\.sha256)
        try #require(shas.count == 2)
        let (largeSHA, smallSHA) = (shas[0], shas[1])
        let cutting = CutOnce(transport, path: Self.chunk(largeSHA, 1))
        let hub = HubClient(base: url, hubID: paired.hubID, token: paired.token, transport: cutting)
        let clock = store.clock
        let engine = SyncEngine(store: store.sync, hub: hub, appVersion: Self.appVersion) { clock.now }

        #expect(try engine.run(allowLarge: false) == .hubNotReached)
        #expect(cutting.takePuts() == [Self.chunk(largeSHA, 0), Self.chunk(largeSHA, 1)])
        #expect(try engine.run(allowLarge: false) == .synced())
        #expect(cutting.takePuts() == [Self.chunk(largeSHA, 1), Self.chunk(smallSHA, 0)])

        let commit = try #require(try store.db.outboxRows(in: TransferState.allCases).first { $0.entityID == capture })
        #expect(commit.state == TransferState.settled.column)
        let epoch = try #require(try store.sync.standing()).epoch
        guard case .ok(let resent) = try hub.mutations(epoch: epoch, bodies: [commit.body]) else {
            Issue.record("the Hub refused the commit sent again")
            return
        }
        #expect(resent.results.map(\.result) == [.duplicate])
        #expect(resent.results.first?.original?.result == .applied)
        try expectFed(store, course: course, capture: capture, hub: hub, epoch: epoch)

        try store.sync.epochChanged(Self.staleEpoch)
        #expect(try engine.run(allowLarge: false) == .synced())
        #expect(try store.sync.standing()?.epoch == epoch)
        #expect(try store.db.outbox(mutationID: commit.mutationID)?.state == TransferState.settled.column)
        #expect(cutting.takePuts() == [])
        try expectFed(store, course: course, capture: capture, hub: hub, epoch: epoch)

        guard case .ok(let reissued) = try hub.reissue() else {
            Issue.record("the Hub refused a reissue")
            return
        }
        #expect(reissued.deviceID == paired.deviceID)
        let renewed = HubClient(base: url, hubID: paired.hubID, token: reissued.token, transport: transport)
        guard case .ok = try renewed.hub() else {
            Issue.record("the Hub refused the reissued token")
            return
        }
        guard case .refused(let old) = try hub.hub() else {
            Issue.record("the Hub took the token the reissue replaced")
            return
        }
        #expect(old.code == .unauthorized)

        try aNoteEditedFromAStaleViewMeetsAConflictThatAdoptingResolves(store, hub: renewed)
        try theSeededSuggestionIsAcceptedWithAnEdit(store, hub: renewed)
        try aCaptureSentByShuffledChunkTasksAcrossAForceQuitIsApplied(store, hub: renewed)
        try aFileImportedIntoALectureIsAboutItsSessionAtTheHub(store, hub: renewed, course: course)
        try aRelationThatReachedTheHubBeforeItsCaptureIsMadeOnceTheCaptureIsThere(store, hub: renewed)
        try aCardReviewedHereHasOneRecallAtTheHubAndOneFromADayAheadIsRefused(store, url: url, hubID: paired.hubID, token: reissued.token)
    }

    /// #210: an answer is one recall at the Hub however often it is sent, one with the clock more than a day ahead is refused
    /// (D41), which the date on the Hub's answers tells beforehand, and the card answered again counts.
    func aCardReviewedHereHasOneRecallAtTheHubAndOneFromADayAheadIsRefused(
        _ store: StoreFixture, url: URL, hubID: String, token: String
    ) throws {
        let clock = store.clock
        let heard = HubClock(now: { clock.now }, elapsedMs: { 0 })
        let hub = HubClient(base: url, hubID: hubID, token: token, transport: URLSessionTransport(), heard: { heard.hear($0) })
        let engine = SyncEngine(store: store.sync, hub: hub, appVersion: Self.appVersion) { clock.now }
        let recalls = Recalls(db: store.db, feed: store.sync.feed)
        let cards = try ["e2e 스택은?", "e2e 큐는?"].map { try store.items.create(ItemData(kind: .flashcard, title: $0, fields: [:])) }
        func rate(_ card: String, _ rating: Rating) throws {
            let answer = Recalls.Answer(round: Self.staleEpoch, cardID: card, front: "", rating: rating, at: clock.now)
            #expect(try recalls.record([answer]).map { try $0.get() } == [.stored])
        }
        func card(_ id: String) throws -> StudyCard { try #require(try recalls.cards().cards.first { $0.id == id }) }
        func fed(_ id: String) throws -> CachedRow? { try store.db.cached(entity: "recall", id: Recalls.recallID(Self.staleEpoch, id)) }

        try rate(cards[0], .again)
        #expect(try engine.run(allowLarge: false) == .synced())
        #expect(!heard.isDeviceAhead)
        #expect(try fed(cards[0]) != nil)
        let sent = try #require(try store.db.outboxRows(entity: "recall").first)
        guard case .ok(let resent) = try hub.mutations(epoch: try #require(try store.sync.standing()).epoch, bodies: [sent.body]) else {
            Issue.record("the Hub refused the recall sent again")
            return
        }
        #expect(resent.results.map(\.result) == [.duplicate])
        #expect(try engine.run(allowLarge: false) == .synced())
        #expect(try store.db.cachedRows(entity: "recall").count == 1)
        #expect(try card(cards[0]).lapses == 1)

        try clock.advance(days: 2)
        #expect(heard.isDeviceAhead)
        try rate(cards[1], .good)
        #expect(try engine.run(allowLarge: false) == .synced())
        #expect(try fed(cards[1]) == nil)
        #expect(try card(cards[1]).refused.map(\.refusal) == [.reason(.schema)])
        #expect(try card(cards[1]).schedule == nil)

        try clock.advance(days: -2)
        try rate(cards[1], .good)
        #expect(try engine.run(allowLarge: false) == .synced())
        #expect(try fed(cards[1]) != nil)
        #expect(try card(cards[1]).schedule?.reps == 1)
        #expect(try recalls.cards().refused == 0)
    }

    /// #253: the Capture waits for an unmetered network and the evidence Relation to it does not, so the Hub refuses the
    /// Relation. Once the Capture went and the feed has it, the Relation goes again without the user, and once.
    func aRelationThatReachedTheHubBeforeItsCaptureIsMadeOnceTheCaptureIsThere(_ store: StoreFixture, hub: HubClient) throws {
        let clock = store.clock
        let engine = SyncEngine(store: store.sync, hub: hub, appVersion: Self.appVersion, largeBlobBytes: 1) { clock.now }
        let capture = try store.captures.open(origin: Origin(type: .camera))
        _ = try store.captures.addFile(captureID: capture, source: InputStream(data: Data("e2e 늦게 가는 사진".utf8)), file: StoreFixture.photo)
        try store.captures.seal(captureID: capture)
        let note = try store.items.create(ItemData(kind: .note, title: "먼저 간 노트", fields: [:]))
        let relation = "item:\(note)|evidence|capture:\(capture)"
        let data = RelationData(from: "item:\(note)", type: .evidence, to: "capture:\(capture)")
        try store.db.enqueue(.createRelation(CreateRelation(mutationID: newID(), id: relation, data: data)), state: .pending)
        func row() throws -> OutboxRow {
            let rows = try store.db.outboxRows(in: TransferState.allCases).filter { $0.entityID == relation }
            return try #require(rows.count == 1 ? rows.first : nil)
        }

        #expect(try engine.run(allowLarge: false) == .synced(largeWaiting: true))
        #expect(try store.db.cached(entity: "item", id: note) != nil)
        #expect(try MutationResult.decoded(row().result)?.reason == .linkTargetMissing)

        #expect(try engine.run(allowLarge: true) == .synced())
        #expect(try store.db.cached(entity: "capture", id: capture) != nil)
        #expect(try engine.run(allowLarge: true) == .synced())

        #expect(try store.db.cached(entity: "relation", id: relation) != nil)
        #expect(try row().state == TransferState.settled.column)
        let made = try row()
        #expect(try engine.run(allowLarge: true) == .synced())
        #expect(try row() == made)
    }

    /// #16 PR6 6b P11: a synthetic PDF imported into the course's lecture of a day makes that day's session, and the
    /// Hub relates the file to it (about).
    func aFileImportedIntoALectureIsAboutItsSessionAtTheHub(_ store: StoreFixture, hub: HubClient, course: String) throws {
        let clock = store.clock
        let shares = Shares(captures: store.captures, campus: Campus(data: store.items))
        let day = LocalDay(date: CalendarDate(year: 2026, month: 3, day: 9)!, tz: "Asia/Seoul")
        let pdf = Data("%PDF-1.4\n% e2e synthetic lecture handout\n%%EOF\n".utf8)
        let lecture = Shares.Lecture(courseID: course, day: day)
        let capture = try #require(try shares.keep(
            origin: Origin(type: .import), text: nil, files: [.bytes(pdf, filename: "e2e 강의자료.pdf", mime: "application/pdf")],
            into: lecture
        ))
        let engine = SyncEngine(store: store.sync, hub: hub, appVersion: Self.appVersion) { clock.now }

        #expect(try engine.run(allowLarge: false) == .synced())

        let session = try #require(try store.items.items().first { $0.kind == .lectureSession && $0.fields["course_id"] == .string(course) })
        #expect(try store.db.cached(entity: "item", id: session.id) != nil)
        let attachment = try #require(try store.db.attachments(captureID: capture).first)
        #expect(try store.db.cached(entity: "relation", id: "attachment:\(attachment.id)|about|item:\(session.id)") != nil)
        #expect(try store.captures.recent().first { $0.id == capture }?.transfer == .committed)
    }

    /// #16 PR6 6a: the chunks go by tasks the system runs in its own order, two of them lost to a force quit that also
    /// takes the sender's memory; what the Hub received says what is left, and the commit is applied once it has all.
    func aCaptureSentByShuffledChunkTasksAcrossAForceQuitIsApplied(_ store: StoreFixture, hub: HubClient) throws {
        let clock = store.clock
        let tasks = FakeTasks()
        let directory = store.root.appending(path: "upload-chunks", directoryHint: .isDirectory)
        func sender() -> BackgroundChunkSender {
            BackgroundChunkSender(tasks: tasks, directory: directory, largeOnAnyNetwork: { false }, requestPass: {})
        }
        func engine(_ sending: BackgroundChunkSender) -> SyncEngine {
            SyncEngine(store: store.sync, hub: hub, sender: sending, appVersion: Self.appVersion) { clock.now }
        }
        let capture = try store.captures.open(origin: Origin(type: .camera))
        let count = 3 * 8 * 1024 * 1024 + 7
        let bytes = Data((0..<count).map { (at: Int) -> UInt8 in UInt8(at * 7 % 253) })
        _ = try store.captures.addFile(captureID: capture, source: InputStream(data: bytes), file: StoreFixture.photo)
        try store.captures.seal(captureID: capture)
        let sha = try #require(try store.sync.uploads().first?.sha256)
        let transport = URLSessionTransport()

        var sending = sender()
        #expect(try engine(sending).run(allowLarge: true) == .synced())
        #expect(tasks.going.count == 4)
        var shuffled = tasks.going.shuffled()
        let sent = [shuffled.removeFirst(), shuffled.removeFirst()]
        tasks.run(sent, through: transport, to: sending)
        tasks.drop(shuffled)
        sending = sender()

        guard case .ok(.session(let session)) = try hub.openUpload(sha256: sha, size: Int64(bytes.count)) else {
            Issue.record("the Hub has no upload session of the Blob sent in part")
            return
        }
        let index = { (one: FakeTasks.Started) in Int64(one.task.label.split(separator: "/")[1])! }
        #expect(Set(session.received) == Set(sent.map(index)))
        #expect(try engine(sending).run(allowLarge: true) == .synced())
        #expect(Set(tasks.going.map(index)) == Set(shuffled.map(index)))
        tasks.run(tasks.going.shuffled(), through: transport, to: sending)
        #expect(try engine(sending).run(allowLarge: true) == .synced())

        #expect(try store.sync.uploads().isEmpty)
        let commit = try #require(try store.db.outboxRows(in: TransferState.allCases).first { $0.entityID == capture })
        #expect(try MutationResult.decoded(commit.result)?.result == .applied)
        #expect(try store.db.cached(entity: "capture", id: capture) != nil)
        #expect(tasks.going.isEmpty)
    }

    /// The title of the note the Suggestion hub_session.py seeds proposes, the one this accept edits it to, and the
    /// synthetic Capture its one Locator rests on.
    static let seededTitle = "e2e 검토 메모"
    static let editedTitle = "e2e 검토 메모 (고침)"
    static let seededCapture = "9b2e4c1a-7d3f-4e8b-a6c5-1f0d2e3c4b5a"

    /// #16 PR8c, as Android's HubE2eTest: the Suggestion hub_session.py seeds is accepted with an edit, and the Hub's own
    /// suggestion.accept makes the Item and its evidence Relation, which takes the Capture out of the Inbox.
    func theSeededSuggestionIsAcceptedWithAnEdit(_ store: StoreFixture, hub: HubClient) throws {
        let clock = store.clock
        let engine = SyncEngine(store: store.sync, hub: hub, appVersion: Self.appVersion) { clock.now }
        let review = Review(db: store.db, files: store.files, copies: store.copies)
        #expect(try engine.run(allowLarge: false) == .synced())
        let before = try review.shown()
        let card = try #require(before.cards.first { card in
            if case .newItem(let item) = card.suggestion.proposal() { return item.title == Self.seededTitle }
            return false
        })
        #expect(card.suggestion.locators() == [.mediaTime(anchor: .capture(Self.seededCapture), startMs: 1_930_000, endMs: 1_985_000)])
        #expect(before.captures.map(\.id).contains(Self.seededCapture))

        #expect(try review.accept(card.id, changes: [.title: .text(Self.editedTitle)]))
        #expect(try engine.run(allowLarge: false) == .synced())

        let accept = try #require(try store.db.outboxRows(in: TransferState.allCases).last { $0.entityID == card.id })
        #expect(try MutationResult.decoded(accept.result)?.result == .applied)
        let after = try review.shown()
        #expect(after.card(card.id)?.decision == .accepted(Review.MadeItem(title: Self.editedTitle, kind: .note)))
        let row = try #require(try store.db.cached(entity: "suggestion", id: card.id))
        let made = try #require(try Suggestion.read(WireJSON.decode([String: JSONValue].self, from: Data(row.data.utf8))).createdItemID)
        #expect(try store.db.cached(entity: "relation", id: "item:\(made)|evidence|capture:\(Self.seededCapture)") != nil)
        #expect(!after.captures.map(\.id).contains(Self.seededCapture))
    }

    /// #16 PR8a: a note saved from what an earlier edit saw meets the Hub's conflict; the record comes with the pull,
    /// and taking the value it kept resolves it.
    func aNoteEditedFromAStaleViewMeetsAConflictThatAdoptingResolves(_ store: StoreFixture, hub: HubClient) throws {
        let clock = store.clock
        let engine = SyncEngine(store: store.sync, hub: hub, appVersion: Self.appVersion) { clock.now }
        let notes = Notes(data: store.items)
        let conflicts = Conflicts(db: store.db)
        let id = try notes.create(title: "트리 정리", body: "트리는 비선형 구조다.")
        #expect(try engine.run(allowLarge: false) == .synced())
        let opened = NoteDraft(try #require(try notes.list().first { $0.id == id && $0.rev != nil }))

        var first = opened
        first.body = "트리는 계층 구조다."
        try notes.save(first)
        #expect(try engine.run(allowLarge: false) == .synced())
        var stale = opened
        stale.body = "트리는 계층을 이루는 비선형 구조다."
        try notes.save(stale)
        let patch = try #require(try store.db.outboxRows(in: TransferState.allCases).last)
        #expect(try engine.run(allowLarge: false) == .synced())

        let answered = try #require(try store.db.outbox(mutationID: patch.mutationID))
        #expect(try MutationResult.decoded(answered.result)?.result == .conflict)
        let record = try #require(try conflicts.shown().first { $0.entityID == id })
        #expect(record.units.map(\.unit.keys) == [["body"]])
        #expect(record.units.first?.hub == ["body": .string("트리는 계층 구조다.")])
        #expect(record.units.first?.submitted == ["body": .string("트리는 계층을 이루는 비선형 구조다.")])

        let unit = try #require(record.units.first).unit
        #expect(try conflicts.resolve(record.id, choices: [unit: .submitted], seen: record.seen) == .queued)
        let resolve = try #require(try store.db.outboxRows(in: TransferState.allCases).last)
        #expect(try engine.run(allowLarge: false) == .synced())

        let resolved = try #require(try store.db.outbox(mutationID: resolve.mutationID))
        #expect(try MutationResult.decoded(resolved.result)?.result == .applied)
        #expect(try conflicts.shown().allSatisfy { $0.id != record.id })
        let kept = try #require(try store.db.cached(entity: "conflict_record", id: record.id))
        let members = try WireJSON.decode([String: JSONValue].self, from: Data(kept.data.utf8))
        #expect(members["set"] == nil)
        #expect(members["resolved"] != nil)
        #expect(try notes.list().first { $0.id == id }?.body == "트리는 계층을 이루는 비선형 구조다.")
    }

    /// The cache holds what the feed holds, each row as the text the Hub sent. The Hub's processing may write rows
    /// after the pull, so only rows of the same rev are compared.
    func expectFed(_ store: StoreFixture, course: String, capture: String, hub: HubClient, epoch: String) throws {
        #expect(try store.db.cached(entity: "item", id: course) != nil)
        #expect(try store.db.cached(entity: "capture", id: capture) != nil)
        #expect(try store.db.cachedRows(entity: "attachment").count == 2)
        guard case .ok(let feed) = try hub.changes(epoch: epoch, since: 0) else {
            Issue.record("the Hub refused the feed")
            return
        }
        #expect(!feed.page.hasMore)
        var compared: [String] = []
        for (change, text) in zip(feed.page.changes, feed.rowTexts) {
            guard let cached = try store.db.cached(entity: change.entity.rawValue, id: change.id), cached.rev == change.rev else {
                continue
            }
            #expect(Array(cached.data.utf8) == text.map { Array($0.utf8) }, "\(change.entity.rawValue) \(change.id)")
            compared.append(change.id)
        }
        #expect(compared.contains(course))
    }

    static func chunk(_ sha256: String, _ index: Int) -> String {
        "/v1/blobs/uploads/\(sha256)/chunks/\(index)"
    }

    /// Drops the connection before the first PUT to path reaches the Hub, as a device leaving coverage would, and
    /// keeps the PUT paths asked.
    final class CutOnce: HubTransport, @unchecked Sendable {
        private let transport: any HubTransport
        private let path: String
        private let lock = NSLock()
        private var cut = true
        private var puts: [String] = []

        init(_ transport: any HubTransport, path: String) {
            self.transport = transport
            self.path = path
        }

        func send(_ request: HubRequest) throws -> HubResponse {
            if request.method == "PUT" {
                lock.lock()
                puts.append(request.url.path)
                let cutting = cut && request.url.path == path
                if cutting { cut = false }
                lock.unlock()
                if cutting { throw FakeHub.ConnectionCut() }
            }
            return try transport.send(request)
        }

        func takePuts() -> [String] {
            lock.lock()
            defer { lock.unlock() }
            let taken = puts
            puts = []
            return taken
        }
    }
}

extension MutationResult {
    /// The answer an Outbox row keeps, read back.
    static func decoded(_ text: String?) throws -> MutationResult? {
        try text.map { try WireJSON.decode(MutationResult.self, from: Data($0.utf8)) }
    }
}
