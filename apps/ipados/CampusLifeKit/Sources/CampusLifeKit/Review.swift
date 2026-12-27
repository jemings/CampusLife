import Foundation
import Wire

/// The review seam (#64, #16 PR8 decision 12, as Android's data/Review.kt): the Inbox as shown, and the decisions on it,
/// each a Mutation queued as UserData's writes are. What it shows is the cache with this device's Mutations of
/// Suggestions and its unfinished creates of Relations laid over it; a card's decision is read from those two alone,
/// never stored (D1). Times show in zone. wrote runs after each call that queued a Mutation, once it is queued.
public final class Review: @unchecked Sendable {
    /// Where a card's decision stands.
    public enum Decision: Sendable, Hashable {
        case open
        /// Queued, or applied and not pulled yet: decided no more, as a queued decision is not taken back.
        case sending
        /// The Hub refused this device's last decision, which is made again as a new Mutation.
        case refused(Rejection)
        /// The Item accepting made, as cached; nil when accepting made none, or before its row came.
        case accepted(MadeItem?)
        case dismissed
        case superseded

        /// Whether the card takes a decision now.
        public var isOpen: Bool {
            switch self {
            case .open, .refused: true
            default: false
            }
        }
    }

    /// The title and kind of the Item an accept made.
    public struct MadeItem: Sendable, Hashable {
        public var title: String
        public var kind: ItemKind

        public init(title: String, kind: ItemKind) {
            self.title = title
            self.kind = kind
        }
    }

    /// One Suggestion as shown. form is nil for one that is only dismissed. pairAccepted when one it conflicts with is
    /// accepted, by the Hub or by a decision of this device on its way. snapshots holds, by sha256, what each web page
    /// Blob its web_snapshot and doc_path Locators rest on was fetched as, of those whose snapshot Artifact is cached;
    /// extractions the current extraction of each such Blob that has one. patchedTitle is the title of the Item a
    /// patch_item changes, as cached; nil for another action, or when that Item is not cached. carry is what a
    /// carry_ink would copy; nil for another action.
    public struct Card: Sendable, Identifiable {
        public let suggestion: Suggestion
        public let decision: Decision
        public let pairAccepted: Bool
        public let form: AcceptForm?
        public let snapshots: [String: Snapshot]
        public let extractions: [String: Excerpts.Extraction]
        public let patchedTitle: String?
        public let carry: InkCarry?

        public var id: String { suggestion.id }

        /// The Item an accepted card leads to: the one accepting made, or the one its patch changed, whether or not this
        /// device has it yet; nil until accepted.
        public var acceptedItemID: String? {
            guard case .accepted = decision else { return nil }
            if let made = suggestion.createdItemID { return made }
            if case .itemPatch(let id, _) = suggestion.proposal() { return id }
            return nil
        }
    }

    /// The Inbox as shown: the cards of the open Suggestions and the unclassified captures, each the last written first,
    /// and the cards of the Suggestions this device decided that are no longer open, the last decided first, at most
    /// Inbox.shownRows. A decision the Hub refused is not one this device decided: its card stays open while it takes a
    /// decision again. A value: it reads no database.
    public struct Shown: Sendable {
        public let cards: [Card]
        public let captures: [Wire.Capture]
        public let decided: [Card]
        let seqs: [String: Int64]
        let others: [String: Card]

        /// The seq of the last Mutation the Outbox holds of a decision on the Suggestion or the Capture id: an accept or a
        /// dismiss, or the evidence Relation of an Item made of the Capture. 0 when it holds none.
        public func seqOf(_ id: String) -> Int64 {
            seqs[id] ?? 0
        }

        func withoutCards() -> Shown { Shown(cards: [], captures: captures, decided: [], seqs: seqs, others: [:]) }

        /// The card of a Suggestion shown, or of one this device decided.
        public func card(_ id: String) -> Card? {
            cards.first { $0.id == id } ?? decided.first { $0.id == id } ?? others[id]
        }
    }

    /// The kinds an unclassified Capture is made into, in the order a screen offers them.
    public static let madeKinds: [ItemKind] = [.announcement, .course, .event, .note, .opportunity, .organization]

    private let db: StoreDatabase
    private let ink: InkQueue
    private let zone: TimeZone
    private let wrote: () -> Void

    public init(db: StoreDatabase, files: BlobFiles, copies: HubCopies, zone: TimeZone = TimeZone(identifier: displayZone) ?? .current, wrote: @escaping () -> Void = {}) {
        self.db = db
        ink = InkQueue(db: db, files: files, copies: copies)
        self.zone = zone
        self.wrote = wrote
    }

    /// Accepts an open Suggestion, or one whose last decision was refused, with the edits changes make; false when it
    /// takes no decision now, as when it is no longer cached. One only dismissed throws, and so do changes the form
    /// judges invalid: the screen shows the form's judgement before an accept.
    @discardableResult
    public func accept(_ suggestionID: String, changes: [Cell: CellValue] = [:]) throws -> Bool {
        // so that what was written before stands before it in the Outbox (rowsThatWait)
        if try isCarry(suggestionID) { try ink.take() }
        return try decide(suggestionID) { suggestion in
            var item: [String: JSONValue]?
            if case .itemPatch(let id, _) = suggestion.proposal(), let row = try db.cached(entity: "item", id: id) {
                item = try jsonValue([String: JSONValue].self, from: row.data)
            }
            guard let form = AcceptForm.of(suggestion, zone: zone, item: item) else {
                throw StoreError.refused("suggestion \(suggestion.id) is only dismissed")
            }
            guard case .ok(let edits) = try form.edits(changes) else {
                throw StoreError.refused("the form judged the changes invalid; it is shown before an accept")
            }
            return .acceptSuggestion(AcceptSuggestion(mutationID: newID(), suggestionID: suggestion.id, edits: edits))
        }
    }

    /// Dismisses an open Suggestion, or one whose last decision was refused; false when it takes no decision now.
    @discardableResult
    public func dismiss(_ suggestionID: String) throws -> Bool {
        try decide(suggestionID) { .dismissSuggestion(DismissSuggestion(mutationID: newID(), suggestionID: $0.id)) }
    }

    /// Makes an Item of kind titled title from an unclassified Capture: the Item and an evidence Relation from it to the
    /// Capture, which leaves the Inbox at once. Returns the Item's id, or nil when the Capture is not unclassified, as
    /// after the first of two presses: that is checked again in the transaction that queues them.
    public func makeItem(captureID: String, title: String, kind: ItemKind) throws -> String? {
        guard Self.madeKinds.contains(kind) else { throw StoreError.refused("a Capture is not made a \(kind.rawValue)") }
        guard !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw StoreError.refused("an Item has a title") }
        let made = try db.inTransaction { () throws -> String? in
            guard try unclassified(captureID) else { return nil }
            let item = newID()
            let data = ItemData(kind: kind, title: nfc(title), fields: [:])
            try db.enqueue(.createItem(CreateItem(mutationID: newID(), id: item, data: data)), state: .pending)
            let relation = RelationData(from: "item:\(item)", type: .evidence, to: "capture:\(captureID)")
            let id = "\(relation.from)|\(relation.type.rawValue)|\(relation.to)"
            try db.enqueue(.createRelation(CreateRelation(mutationID: newID(), id: id, data: relation)), state: .pending)
            return item
        }
        if made != nil { wrote() }
        return made
    }

    /// The Inbox as it stands now.
    public func shown() throws -> Shown {
        let layers = try read()
        var decoded: [String: Suggestion] = [:]
        for row in layers.inbox.suggestions {
            if let suggestion = try? Suggestion.read(row) { decoded[suggestion.id] = suggestion }
        }
        func suggestion(_ id: String) -> Suggestion? {
            if let known = decoded[id] { return known }
            let read = layers.suggestions[id].flatMap { try? Suggestion.read($0) }
            decoded[id] = read
            return read
        }
        let open = layers.inbox.suggestions.compactMap { row -> Suggestion? in
            guard case .string(let id)? = row["id"] else { return nil }
            return suggestion(id)
        }
        let openIDs = Set(open.map(\.id))
        var decided: [Suggestion] = []
        for row in layers.last.values.sorted(by: { $0.seq > $1.seq }) where decided.count < Inbox.shownRows {
            guard !openIDs.contains(row.entityID), row.state != TransferState.rejected.column else { continue }
            if let shown = suggestion(row.entityID) { decided.append(shown) }
        }
        let others = layers.last.keys.compactMap(suggestion)
        var wanted: [String] = []
        for shown in open + decided + others {
            if case .itemPatch(let id, _) = shown.proposal() { wanted.append(id) }
            if shown.state == .accepted, let made = shown.createdItemID { wanted.append(made) }
        }
        var items: [String: [String: JSONValue]] = [:]
        for row in try db.cached(entity: "item", ids: Array(Set(wanted))) {
            items[row.id] = try? jsonValue([String: JSONValue].self, from: row.data)
        }

        var written: [WrittenInk.Note]?
        var waits: [Int64: Set<Int64>]?
        var carries: [String: InkCarry] = [:]
        for shown in open + decided + others where carries[shown.id] == nil {
            guard case .inkCarry(let from, let to) = shown.proposal() else { continue }
            let notes = try written ?? ink.files.written.entries().map(\.note)
            written = notes
            var carry = try db.inkCarry(from: from, to: to, written: notes)
            if let last = layers.last[shown.id], last.isIn(unsentStates) {
                let waiting = try waits ?? db.rowsThatWait()
                waits = waiting
                carry.isWaiting = waiting[last.seq] != nil
            }
            carries[shown.id] = carry
        }

        func sending(_ id: String) -> Bool {
            layers.last[id].map { overlaidStates.map(\.column).contains($0.state) } ?? false
        }
        func accepted(_ id: String) -> Bool {
            suggestion(id)?.state == .accepted || (sending(id) && layers.last[id]?.op == "suggestion.accept")
        }
        func card(_ suggestion: Suggestion) -> Card {
            let locators = suggestion.locators()
            var patched: [String: JSONValue]?
            if case .itemPatch(let id, _) = suggestion.proposal() { patched = items[id] }
            var snapshots: [String: Snapshot] = [:]
            var extractions: [String: Excerpts.Extraction] = [:]
            for blob in locators.compactMap(Excerpts.pageOf) {
                snapshots[blob] = layers.snapshots[blob]
                extractions[blob] = layers.extractions[blob]
            }
            var title: String?
            if case .string(let text)? = patched?["title"] { title = text }
            return Card(
                suggestion: suggestion,
                decision: decision(suggestion, last: layers.last[suggestion.id]) { items[$0].flatMap(Self.madeItem) },
                pairAccepted: suggestion.conflictsWith.contains(where: accepted),
                form: AcceptForm.of(suggestion, zone: zone, item: patched),
                snapshots: snapshots, extractions: extractions, patchedTitle: title,
                carry: carries[suggestion.id]
            )
        }
        var seqs = layers.captureSeqs
        for (id, row) in layers.last {
            seqs[id] = row.seq
        }
        var otherCards: [String: Card] = [:]
        for other in others {
            otherCards[other.id] = card(other)
        }
        return Shown(
            cards: open.map(card), captures: layers.inbox.captures, decided: decided.map(card), seqs: seqs, others: otherCards
        )
    }

    private struct Layers {
        let inbox: Inbox
        let suggestions: [String: [String: JSONValue]]
        let snapshots: [String: Snapshot]
        let extractions: [String: Excerpts.Extraction]
        /// The last outbox row of a decision on each Suggestion, by its id.
        let last: [String: OutboxRow]
        /// The seq of the last unfinished evidence Relation made of each Capture, by its id.
        let captureSeqs: [String: Int64]
    }

    private func read() throws -> Layers {
        var rows: [CachedEntity] = []
        var artifacts: [[String: JSONValue]] = []
        for row in try db.reviewCached() {
            let data = try jsonValue([String: JSONValue].self, from: row.data)
            if row.entity == EntityName.artifact.rawValue {
                artifacts.append(data)
            } else {
                rows.append(CachedEntity(entity: EntityName(rawValue: row.entity), id: row.id, rev: row.rev, data: data))
            }
        }
        var last: [String: OutboxRow] = [:]
        var captureSeqs: [String: Int64] = [:]
        for row in try db.reviewOutbox() {
            if row.entity == EntityName.suggestion.rawValue {
                last[row.entityID] = row
                continue
            }
            guard case .createRelation(let create) = try jsonValue(Mutation.self, from: row.body) else { continue }
            rows.append(CachedEntity(entity: .relation, id: create.id, rev: 0, data: [
                "id": .string(create.id), "from": .string(create.data.from), "type": .string(create.data.type.rawValue),
                "to": .string(create.data.to),
            ]))
            if create.data.to.hasPrefix("capture:") {
                captureSeqs[String(create.data.to.dropFirst("capture:".count))] = row.seq
            }
        }
        var suggestions: [String: [String: JSONValue]] = [:]
        for row in rows where row.entity == .suggestion {
            suggestions[row.id] = row.data
        }
        return Layers(
            inbox: try Inbox(rows: rows), suggestions: suggestions, snapshots: Snapshot.of(artifacts),
            extractions: Self.extractions(of: artifacts), last: last, captureSeqs: captureSeqs
        )
    }

    private func isCarry(_ suggestionID: String) throws -> Bool {
        guard let cached = try db.cached(entity: EntityName.suggestion.rawValue, id: suggestionID),
              case .inkCarry = try Suggestion.read(jsonValue([String: JSONValue].self, from: cached.data)).proposal()
        else { return false }
        return true
    }

    private func decide(_ suggestionID: String, _ mutation: (Suggestion) throws -> Mutation) throws -> Bool {
        let queued = try db.inTransaction { () throws -> Bool in
            guard let cached = try db.cached(entity: EntityName.suggestion.rawValue, id: suggestionID) else { return false }
            let suggestion = try Suggestion.read(try jsonValue([String: JSONValue].self, from: cached.data))
            let last = try db.lastOutbox(entity: EntityName.suggestion.rawValue, entityID: suggestionID)
            guard decision(suggestion, last: last, item: { _ in nil }).isOpen else { return false }
            let decided = try mutation(suggestion)
            var editions: Editions?
            if case .acceptSuggestion = decided, case .inkCarry(let from, let to) = suggestion.proposal() { editions = .carry(from: from, to: to) }
            try db.enqueue(decided, state: .pending, editions: editions)
            return true
        }
        if queued { wrote() }
        return queued
    }

    private func decision(_ suggestion: Suggestion, last: OutboxRow?, item: (String) -> MadeItem?) -> Decision {
        if let last, overlaidStates.map(\.column).contains(last.state) { return .sending }
        switch suggestion.state {
        case .accepted: return .accepted(suggestion.createdItemID.flatMap(item))
        case .dismissed: return .dismissed
        case .superseded: return .superseded
        default: break
        }
        guard let last else { return .open }
        if last.state == TransferState.rejected.column { return .refused(Rejection.of(result: last.result)) }
        // A conflict means the Hub decided the Suggestion, before (a conflict on state) or by this accept, whose patch
        // lost every key it set and is recorded accepted all the same: still open in the cache, it waits for the pull.
        if decidedResult(last.result)?["result"] == .string(MutationOutcome.conflict.rawValue) { return .sending }
        return .open
    }

    /// Whether captureID is cached and unclassified, as the Inbox decides it, read from that Capture's anchors alone.
    private func unclassified(_ captureID: String) throws -> Bool {
        guard try db.cached(entity: EntityName.capture.rawValue, id: captureID) != nil else { return false }
        var anchors = ["capture:\(captureID)"]
        for row in try db.cached(entity: EntityName.attachment.rawValue, holding: captureID) {
            let attachment = try jsonValue(Attachment.self, from: row.data)
            guard attachment.captureID == captureID else { continue }
            anchors += ["attachment:\(attachment.id)", "blob:\(attachment.blobSHA256)"]
        }
        for anchor in anchors where try db.reaches(anchor) {
            return false
        }
        return true
    }

    /// The current extraction (currentArtifact) of each Blob among artifacts' extractions, by its sha256.
    private static func extractions(of artifacts: [[String: JSONValue]]) -> [String: Excerpts.Extraction] {
        var subjects = Set<String>()
        for artifact in artifacts {
            if artifact["artifact_type"] == .string("extraction"), case .string(let subject)? = artifact["subject_ref"],
               subject.hasPrefix("blob:") {
                subjects.insert(subject)
            }
        }
        var found: [String: Excerpts.Extraction] = [:]
        for subject in subjects {
            guard let current = currentArtifact(artifacts, subjectRef: subject, artifactType: "extraction"),
                  case .string(let id)? = current["id"], case .string(let body)? = current["content_blob"]
            else { continue }
            found[String(subject.dropFirst("blob:".count))] = Excerpts.Extraction(id: id, body: body)
        }
        return found
    }

    private static func madeItem(_ row: [String: JSONValue]) -> MadeItem? {
        guard case .string(let title)? = row["title"], case .string(let kind)? = row["kind"] else { return nil }
        return MadeItem(title: title, kind: ItemKind(rawValue: kind))
    }
}
