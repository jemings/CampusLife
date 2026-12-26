import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Synthetic rows of the Hub's feed about cards, as Android's HubRows gives them.
enum CardRows {
    static let ds = id(10)
    static let la = id(11)

    static func id(_ at: Int) -> String {
        let hex = String(at, radix: 16)
        return String(repeating: "0", count: 8 - hex.count) + hex + "-0000-4000-8000-" + String(repeating: "0", count: 12 - hex.count) + hex
    }

    static func course(_ at: Int, _ title: String) -> Change { item(at, "course", title) }

    static func card(
        _ at: Int, _ front: String, course: Int? = nil, explanation: String? = nil, fields: [String: JSONValue] = [:], deleted: Bool = false
    ) -> Change {
        var fields = fields
        if let course { fields["course_id"] = .string(id(course)) }
        return item(at, "flashcard", front, fields, explanation.map { ["body": .string($0)] } ?? [:], deleted: deleted)
    }

    static func exam(_ at: Int, _ title: String, course: Int, startsAt: String? = nil) -> Change {
        item(at, "exam", title, ["course_id": .string(id(course))], startsAt.map { ["starts_at": .string($0)] } ?? [:])
    }

    static func recall(_ at: Int, card: Int, _ rating: String, _ on: String) -> Change { recall(id(at), card: card, rating, on) }

    static func recall(_ id: String, card: Int, _ rating: String, _ on: String) -> Change {
        Change(entity: .recall, id: id, rev: 1, deleted: false, data: [
            "id": .string(id), "item_id": .string(Self.id(card)), "rating": .string(rating), "at": .string(on),
        ])
    }

    static func purged(_ at: Int) -> Change { Change(entity: .item, id: id(at), rev: 3, deleted: true) }

    private static func item(
        _ at: Int, _ kind: String, _ title: String, _ fields: [String: JSONValue] = [:], _ more: [String: JSONValue] = [:], deleted: Bool = false
    ) -> Change {
        var data: [String: JSONValue] = [
            "id": .string(id(at)), "kind": .string(kind), "schema_version": .integer(1), "title": .string(title), "fields": .object(fields),
            "rev": .integer(deleted ? 2 : 1),
        ]
        if deleted { data["deleted_at"] = .string("2026-03-03T00:00:00.000Z") }
        return Change(entity: .item, id: id(at), rev: deleted ? 2 : 1, deleted: false, data: data.merging(more) { _, more in more })
    }
}

/// "카드 복습" over a store of its own, whose gate the test holds as a pass does. It is Wednesday 2026-03-04, 10:00 in Seoul.
final class CardsRig {
    typealias F = StoreFixture

    let store: StoreFixture
    private(set) var gate = AgendaModelTests.HeldGate()
    let timer = ManualTimer()
    let hub: HubClock
    private(set) var recalls: Recalls
    private(set) var model: CardsModel
    private(set) var window: CardsWindow
    private var works: (writes: OrderedStoreWork, reads: OrderedStoreWork)
    private var cursor: Int64 = 0

    init(_ changes: [Change] = []) throws {
        store = try StoreFixture(clock: "2026-03-04T01:00:00.000Z")
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        let clock = store.clock
        hub = HubClock(now: { clock.now }, elapsedMs: { 0 })
        works = (OrderedStoreWork(gate: gate), OrderedStoreWork(gate: Ungated()))
        recalls = Recalls(db: store.db, feed: store.sync.feed)
        model = CardsModel(data: recalls, writes: works.writes, reads: works.reads, hub: hub, now: { clock.now }, timer: timer)
        window = model.window()
        try pull(changes)
    }

    /// The process ends, whatever waits, and another opens the store with one window made again from text.
    func startAgain(_ text: String? = nil) throws {
        gate.end()
        works.writes.idle()
        gate = AgendaModelTests.HeldGate()
        try store.reopen()
        let clock = store.clock
        works = (OrderedStoreWork(gate: gate), OrderedStoreWork(gate: Ungated()))
        recalls = Recalls(db: store.db, feed: store.sync.feed)
        model = CardsModel(data: recalls, writes: works.writes, reads: works.reads, hub: hub, now: { clock.now }, timer: timer)
        window = model.window()
        if let text { window.restore(text) }
        model.reload()
        works.reads.idle()
    }

    /// Every write and read asked for has ended.
    func settle() {
        works.writes.idle()
        works.reads.idle()
    }

    /// Every read asked for has ended, whatever holds the store.
    func read() { works.reads.idle() }

    /// One finished pull of changes, and what the app does after a pass.
    func pull(_ changes: [Change], hasMore: Bool = false) throws {
        try store.sync.beginPull()
        try page(changes, hasMore: hasMore)
        model.reload()
        read()
    }

    func page(_ changes: [Change], hasMore: Bool = false) throws {
        cursor += 1
        let epoch = try #require(try store.sync.standing()).epoch
        try store.sync.applyPage(ChangesPage(hubID: F.hubID, epoch: epoch, changes: changes, nextSince: cursor, hasMore: hasMore))
    }

    func fillTheDisk() throws {
        try store.db.connection.execute(script: """
            CREATE TRIGGER full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END;
            """)
    }

    func freeTheDisk() throws { try store.db.connection.execute(script: "DROP TRIGGER full;") }

    // MARK: what is there

    /// The recalls that wait to be sent, in the order made.
    func pending() throws -> [OutboxRow] { try store.db.outboxRows(in: [.pending], entity: "recall") }

    func recorded() throws -> [RecallData] { try pending().map(Self.data) }

    static func data(_ row: OutboxRow) throws -> RecallData {
        guard case .createRecall(let create) = try jsonValue(Mutation.self, from: row.body) else { throw StoreError.corrupt("no recall") }
        return create.data
    }

    /// The Hub's answer to each recall that waits.
    func answer(_ outcome: MutationOutcome, _ reason: RejectReason? = nil) throws {
        try store.sync.onResults(try pending().map { MutationResult(mutationID: $0.mutationID, result: outcome, reason: reason) })
    }

    var deck: Deck { get throws { try #require(window.state.deck) } }

    func card(_ at: Int) throws -> StudyCard { try #require(try deck.card(CardRows.id(at))) }

    var round: CardsWindow.Round { get throws { try #require(window.state.round) } }

    /// Turns the card numbered at, which must be the one asked about, and rates it.
    func rate(_ at: Int, _ rating: Rating, in other: CardsWindow? = nil) throws {
        let window = other ?? window
        try #require(window.state.round?.card == CardRows.id(at))
        window.reveal(CardRows.id(at))
        window.rate(CardRows.id(at), rating)
    }
}
