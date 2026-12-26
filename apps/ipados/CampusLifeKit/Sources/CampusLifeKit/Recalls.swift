import Foundation
import Wire

/// The seam of card reviews (#210, Android's data/Recalls.kt): the cards with every recall that counts, and record, which
/// queues more. A recall is only ever created (D41), and no schedule is stored: it is computed from the cached recalls and
/// those the Outbox keeps, one of an id. wrote runs after a call that queued any.
public final class Recalls: @unchecked Sendable {
    /// The rating the user gave a card at at, in the review round.
    struct Answer: Sendable, Hashable {
        let round: String
        let cardID: String
        /// The card's front as it was asked, to say which it was once it is gone.
        let front: String
        let rating: Rating
        let at: Instant

        var recall: Recall { Recall(id: Recalls.recallID(round, cardID), itemID: cardID, rating: rating, at: at) }
    }

    /// What became of an answer.
    enum Recorded: Sendable, Hashable {
        case stored
        /// The card was rated in that review before: one counts, and this one queued nothing.
        case already
        /// The card is not here any more, and nothing was stored.
        case gone
    }

    private let db: StoreDatabase
    private let items: UserData
    private let feed: Feed
    private let wrote: () -> Void

    public init(db: StoreDatabase, feed: Feed, wrote: @escaping () -> Void = {}) {
        self.db = db
        items = UserData(db: db)
        self.feed = feed
        self.wrote = wrote
    }

    /// The id of the recall of cardID in the review round, a UUIDv4 in form (D4): however often a card is rated in one
    /// review, and whatever process rates it, it is one recall.
    static func recallID(_ round: String, _ cardID: String) -> String { derivedID(round, "recall/\(cardID)", 0) }

    /// Has changed called as how much of the feed the cache holds changes.
    func follow(_ changed: @escaping @Sendable () -> Void) { feed.changed = changed }

    // MARK: what is stored

    /// Holding the store: queues answers in their order, each in a transaction of its own, so that one the store fails takes
    /// no other with it.
    func record(_ answers: [Answer]) -> [Result<Recorded, any Error>] {
        let recorded = answers.map { answer in Result { try db.inTransaction { try queue(answer) } } }
        if recorded.contains(where: { (try? $0.get()) == .stored }) { wrote() }
        return recorded
    }

    /// Holding the transaction. A rating the Hub refused is none: this one takes its place in the Outbox, under a mutation_id
    /// of its own, as the Hub answers the one it refused as it did before (D41). While the cards are read again one that is not
    /// here may still come, and the Hub judges its recall.
    private func queue(_ answer: Answer) throws -> Recorded {
        let recall = answer.recall
        let queued = try db.lastOutbox(entity: Self.entity, entityID: recall.id)
        let refused = queued.flatMap { $0.isIn([.rejected]) ? $0 : nil }
        if queued != nil, refused == nil { return .already }
        if try db.cached(entity: Self.entity, id: recall.id) != nil { return .already }
        if let card = try items.shown(EntityRef(entity: .item, id: answer.cardID)) {
            if card.deleted { return .gone }
        } else if feed.read != .again {
            return .gone
        }
        if let refused { try db.removeOutbox(seq: refused.seq) }
        let data = RecallData(itemID: answer.cardID, rating: answer.rating, at: answer.at)
        try db.enqueue(.createRecall(CreateRecall(mutationID: newID(), id: recall.id, data: data)), state: .pending)
        return .stored
    }

    // MARK: what is shown

    /// The cards as the last commit left them, whatever pass holds the store.
    func cards() throws -> Cards {
        let (rows, read) = try feed.over {
            try db.snapshot { db in
                Rows(
                    items: try UserData(db: db).items(), cached: try db.cachedRows(entity: Self.entity),
                    own: try db.outboxRows(entity: Self.entity), hasReadNothing: try db.meta()?.cursor == 0
                )
            }
        }
        // A process that ended as the feed was read again left the cache empty.
        return try Self.cards(of: rows, feed: read == .unknown && rows.hasReadNothing ? .again : read)
    }

    private struct Rows {
        let items: [UserData.ItemView]
        let cached: [CachedRow]
        /// Those this iPad made, whatever became of them. One settled is here beside its cached row, so it is never missing
        /// from both while the one takes over from the other.
        let own: [OutboxRow]
        let hasReadNothing: Bool
    }

    private static func cards(of rows: Rows, feed: FeedRead) throws -> Cards {
        var recalls: [String: Recall] = [:]
        var refused: [String: [RefusedRecall]] = [:]
        for row in rows.own {
            guard case .createRecall(let create)? = try? jsonValue(Mutation.self, from: row.body) else { continue }
            if row.isIn([.rejected]) {
                refused[create.data.itemID, default: []].append(RefusedRecall(id: create.id, refusal: Rejection.of(result: row.result)))
            } else {
                recalls[create.id] = Recall(id: create.id, itemID: create.data.itemID, rating: create.data.rating, at: create.data.at)
            }
        }
        for row in rows.cached {
            if let recall = try? jsonValue(Recall.self, from: row.data) { recalls[recall.id] = recall }
        }
        let recalled = Dictionary(grouping: recalls.values, by: \.itemID)
        var cards: [StudyCard] = [], courses: [StudyCourse] = [], exams: [Exam] = []
        for view in rows.items {
            switch view.kind {
            case .flashcard:
                guard case .flashcard(let fields)? = view.typedFields else { continue }
                cards.append(try card(view, fields, recalled[view.id] ?? [], refused[view.id] ?? []))
            case .course:
                courses.append(StudyCourse(id: view.id, title: view.title ?? ""))
            case .exam:
                guard case .exam(let fields)? = view.typedFields else { continue }
                exams.append(exam(view, fields))
            default:
                continue
            }
        }
        cards.sort { $0.id < $1.id }
        return Cards(cards: cards, courses: courses, exams: exams, refused: rows.own.count { $0.isIn([.rejected]) }, feed: feed)
    }

    private static func card(
        _ view: UserData.ItemView, _ fields: FlashcardFields, _ recalls: [Recall], _ refused: [RefusedRecall]
    ) throws -> StudyCard {
        var explanation: String?
        if case .string(let body)? = view.row["body"], !body.allSatisfy(\.isWhitespace) { explanation = body }
        return try StudyCard(
            id: view.id, front: view.title ?? "", explanation: explanation, courseID: fields.courseID,
            mcq: fields.mcq.flatMap { 0 <= $0.answer && $0.answer < Int64($0.choices.count) ? $0 : nil },
            evidence: locators(fields.refs ?? []), recalls: recalls, refused: refused
        )
    }

    /// The Locators of a card's evidence_refs; one that does not read is left out rather than the card.
    private static func locators(_ refs: [JSONValue]) -> [Locator] {
        refs.flatMap { ref -> [Locator] in
            guard case .object(let members) = ref, case .array(let locators)? = members["locators"] else { return [] }
            return locators.compactMap { if case .object(let locator) = $0 { try? Locator.read(locator) } else { nil } }
        }
    }

    /// On the days the agenda gives it; one whose dates do not read has none.
    private static func exam(_ view: UserData.ItemView, _ fields: ExamFields) -> Exam {
        let days = view.item.flatMap { item in always.flatMap { try? Agenda.entries([item], window: $0) } }?.map(\.days) ?? []
        return Exam(id: view.id, title: view.title ?? "", courseID: fields.courseID, day: days.map(\.first).min(), lastDay: days.map(\.last).max())
    }

    private static let always = CalendarDate(year: 1, month: 1, day: 1).flatMap { first in
        CalendarDate(year: 9999, month: 12, day: 31).flatMap { try? DateRange(first: first, last: $0) }
    }
    private static let entity = EntityName.recall.rawValue
}

extension UserData.ItemView {
    fileprivate var typedFields: ItemFields? { try? ItemFields.read(kind: kind, fields: fields) }
}
