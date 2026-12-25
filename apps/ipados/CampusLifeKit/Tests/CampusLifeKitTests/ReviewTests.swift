import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The Inbox and the decisions on it (#64, #16 PR8 decision 12), as Android's data/ReviewTest walks them: each decision a
/// Mutation in the Outbox, its state read from the cache and the Outbox alone.
final class ReviewTests {
    static let hub = "c56a4180-65aa-42ec-a945-5fd21dec0538"
    static let epoch = "e4eaaaf2-d142-41ff-9e1f-2b3c4d5e6f70"
    static let artifact = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"
    static let item = "16fd2706-8baf-433b-82eb-8c7fada847da"
    static let sha = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
    static let device = "6f1e2d3c-4b5a-4968-8776-5e4d3c2b1a09"

    final class Counter: @unchecked Sendable {
        var count = 0
    }

    let store: StoreFixture
    let review: Review
    let wrote = Counter()
    var rev: Int64 = 0

    init() throws {
        let store = try StoreFixture(clock: "2026-03-02T01:00:00.000Z")
        try store.sync.knowHub(hubID: Self.hub, epoch: Self.epoch)
        self.store = store
        let counter = wrote
        review = Review(db: store.db, wrote: { counter.count += 1 })
    }

    // MARK: helpers

    static func json(_ text: String) throws -> [String: JSONValue] {
        try WireJSON.decode([String: JSONValue].self, from: Data(text.utf8))
    }

    static func create(_ title: String, _ kind: String) -> String {
        kind == "assignment"
            ? #"{"kind":"assignment","title":"\#(title)","due_at":"2026-03-16T14:59:00.000Z","fields":{"course_id":"\#(item)"}}"#
            : #"{"kind":"\#(kind)","title":"\#(title)","fields":{}}"#
    }

    static func suggestion(
        _ proposed: String, action: String = "create_item", id: String = UUID().uuidString.lowercased(), state: String = "open",
        evidence: String = "[]", conflictsWith: String? = nil, created: String? = nil
    ) -> String {
        let pair = conflictsWith.map { #","conflicts_with":["\#($0)"]"# } ?? ""
        let made = created.map { #","created_item_id":"\#($0)""# } ?? ""
        return """
            {"id":"\(id)","source_artifact_id":"\(artifact)","action":"\(action)","proposed":\(proposed),"evidence":\(evidence),
            "fingerprint":"\(sha)","state":"\(state)"\(pair)\(made)}
            """
    }

    static func capture(_ id: String = UUID().uuidString.lowercased(), minute: Int = 0) -> String {
        #"{"id":"\#(id)","device_id":"\#(device)","created_at":"2026-03-02T00:\#(String(format: "%02d", minute)):00.000Z","origin":{"type":"manual"}}"#
    }

    func change(_ entity: EntityName, _ row: String) throws -> Change {
        let data = try Self.json(row)
        guard case .string(let id)? = data["id"] else { throw StoreError.refused("no id") }
        rev += 1
        return Change(entity: entity, id: id, rev: rev, deleted: false, data: data)
    }

    /// Pulls rows as the Hub's feed carries them; a suggestion row's id is returned.
    @discardableResult
    func pull(_ entity: EntityName, _ rows: String...) throws -> String {
        let changes = try rows.map { try change(entity, $0) }
        try pull(changes)
        return changes.first?.id ?? ""
    }

    func pull(_ changes: [Change]) throws {
        try store.sync.beginPull()
        try store.sync.applyPage(ChangesPage(hubID: Self.hub, epoch: Self.epoch, changes: changes, nextSince: rev, hasMore: false))
    }

    func hubHas(_ row: String) throws -> String {
        try pull(.suggestion, row)
    }

    func sent() throws -> [OutboxRow] {
        try store.db.outboxRows(in: [.pending])
    }

    func mutations() throws -> [Mutation] {
        try sent().map { try WireJSON.decode(Mutation.self, from: Data($0.body.utf8)) }
    }

    func answerAll(_ outcome: MutationOutcome, reason: RejectReason? = nil, conflicted: [String]? = nil) throws {
        let batch = try store.sync.nextBatch()
        try store.sync.onResults(batch.map {
            MutationResult(mutationID: $0.mutationID, result: outcome, reason: reason, conflictedFields: conflicted)
        })
    }

    func decision(_ id: String) throws -> Review.Decision? {
        try review.shown().card(id)?.decision
    }

    // MARK: decisions

    @Test func decisionsMadeOfflineWaitInTheOutboxInOrderAndShowOnTheirWay() throws {
        let accepted = try hubHas(Self.suggestion(Self.create("과제 2", "assignment")))
        let dismissed = try hubHas(Self.suggestion(Self.create("동아리 박람회", "event")))
        #expect(try review.shown().cards.map(\.id) == [dismissed, accepted])

        #expect(try review.accept(accepted))
        #expect(try review.dismiss(dismissed))

        #expect(try sent().map { "\($0.op) \($0.entityID)" } == ["suggestion.accept \(accepted)", "suggestion.dismiss \(dismissed)"])
        #expect(try review.shown().cards.map(\.decision) == [.sending, .sending])

        try answerAll(.applied)
        let made = UUID().uuidString.lowercased()
        try pull([
            try change(.suggestion, Self.suggestion(Self.create("과제 2", "assignment"), id: accepted, state: "accepted", created: made)),
            try change(.suggestion, Self.suggestion(Self.create("동아리 박람회", "event"), id: dismissed, state: "dismissed")),
            try change(.item, #"{"id":"\#(made)","kind":"assignment","schema_version":1,"title":"과제 2","fields":{"course_id":"\#(Self.item)"},"rev":1}"#),
        ])

        let now = try review.shown()
        #expect(now.cards.isEmpty)
        #expect(now.card(accepted)?.decision == .accepted(Review.MadeItem(title: "과제 2", kind: .assignment)))
        #expect(now.card(dismissed)?.decision == .dismissed)
    }

    @Test func anAcceptedCardLeadsToTheItemItMadeOrPatchedWhetherOrNotThisDeviceHasIt() throws {
        let made = UUID().uuidString.lowercased()
        let new = Self.create("과제 2", "assignment")
        let patch = #"{"entity":"item","id":"\#(Self.item)","set":{"due_at":{"from":null,"to":"2026-03-23T14:59:00.000Z"}}}"#
        let created = try hubHas(Self.suggestion(new))
        let patched = try hubHas(Self.suggestion(patch, action: "patch_item"))
        let dismissed = try hubHas(Self.suggestion(patch, action: "patch_item"))
        #expect(try review.accept(created))
        #expect(try review.accept(patched))
        #expect(try review.dismiss(dismissed))
        #expect(try [created, patched, dismissed].map { try review.shown().card($0)?.acceptedItemID } == [nil, nil, nil])

        try answerAll(.applied)
        try pull([
            try change(.suggestion, Self.suggestion(new, id: created, state: "accepted", created: made)),
            try change(.suggestion, Self.suggestion(patch, action: "patch_item", id: patched, state: "accepted")),
            try change(.suggestion, Self.suggestion(patch, action: "patch_item", id: dismissed, state: "dismissed")),
        ])

        #expect(try [created, patched, dismissed].map { try review.shown().card($0)?.acceptedItemID } == [made, Self.item, nil])
    }

    @Test func aDecisionAnotherDeviceBeatShowsTheHubsDecisionOnceThePullBringsIt() throws {
        let id = try hubHas(Self.suggestion(Self.create("과제 2", "assignment")))

        #expect(try review.accept(id))
        try answerAll(.conflict, conflicted: ["state"])
        #expect(try decision(id) == .sending)

        try pull(.suggestion, Self.suggestion(Self.create("과제 2", "assignment"), id: id, state: "dismissed"))

        #expect(try decision(id) == .dismissed)
        #expect(try review.shown().cards.isEmpty)
    }

    @Test func aRefusedDecisionShowsItsReasonOnTheCardAndIsDecidedAgainAsANewMutation() throws {
        let id = try hubHas(Self.suggestion(Self.create("과제 2", "assignment")))
        #expect(try review.accept(id, changes: [.title: .text("과제 2 (고침)")]))
        let refused = try #require(try sent().first)
        try answerAll(.rejected, reason: .schema)

        #expect(try review.shown().cards.map(\.id) == [id])
        #expect(try decision(id) == .refused(.reason(.schema)))

        #expect(try review.accept(id))
        let again = try #require(try sent().first)
        #expect(again.mutationID != refused.mutationID)
        #expect(try store.db.outbox(mutationID: refused.mutationID)?.state == TransferState.rejected.column)
        #expect(try decision(id) == .sending)
    }

    /// #16 PR8 decision 12: an accept the user did not edit goes out without edits.
    @Test func anAcceptNobodyEditedGoesOutWithoutEditsAndAnEditedOneCarriesOnlyTheCellsChanged() throws {
        let plain = try hubHas(Self.suggestion(Self.create("과제 2", "assignment")))
        let edited = try hubHas(Self.suggestion(Self.create("과제 3", "assignment")))

        try review.accept(plain)
        try review.accept(edited, changes: [.title: .text("과제 3 (고침)"), .body: .empty, .dueText: .text("")])

        let bodies = try sent().map { try Self.json($0.body) }
        #expect(bodies.count == 2)
        #expect(bodies.first?["edits"] == nil)
        #expect(bodies.last?["edits"] == .object(["title": .string("과제 3 (고침)")]))
    }

    @Test func aPatchAcceptTakesOnlyTheKeysItsSetProposes() throws {
        let id = try hubHas(Self.suggestion(
            #"{"entity":"item","id":"\#(Self.item)","set":{"due_at":{"from":"2026-03-16T14:59:00.000Z","to":"2026-03-23T14:59:00.000Z"}}}"#,
            action: "patch_item"
        ))

        #expect(throws: AcceptFormMisuse.self) { try self.review.accept(id, changes: [.title: .text("과제 2")]) }
        #expect(try sent().isEmpty)
    }

    @Test func decidingACardTwiceQueuesOneMutationAndACardWaitingToBeSentTakesNoOtherDecision() throws {
        let id = try hubHas(Self.suggestion(Self.create("과제 2", "assignment")))

        #expect(try review.accept(id))
        #expect(try !review.accept(id))
        #expect(try !review.dismiss(id))

        #expect(try sent().map(\.op) == ["suggestion.accept"])
        try answerAll(.applied)
        #expect(try !review.dismiss(id))
        #expect(try store.db.outboxRows(in: TransferState.allCases).filter { $0.entity == "suggestion" }.count == 1)
    }

    @Test func aDecisionTheHubAppliedStaysLockedWhileItsPullHasNotCome() throws {
        let id = try hubHas(Self.suggestion(Self.create("과제 2", "assignment")))
        #expect(try review.accept(id))
        try answerAll(.applied)

        #expect(try decision(id) == .sending)
        #expect(try !review.dismiss(id))
        try store.sync.beginPull()
        #expect(try decision(id) == .sending)
        #expect(try !review.dismiss(id))
    }

    @Test func aPatchAcceptThatLostEveryKeyStaysLockedUntilThePull() throws {
        let id = try hubHas(Self.suggestion(
            #"{"entity":"item","id":"\#(Self.item)","set":{"due_at":{"from":"2026-03-16T14:59:00.000Z","to":"2026-03-23T14:59:00.000Z"}}}"#,
            action: "patch_item"
        ))
        #expect(try review.accept(id))
        try answerAll(.conflict, conflicted: ["due_at"])
        try pull([])

        #expect(try decision(id) == .sending)
        #expect(try !review.accept(id))
    }

    @Test func aCardWhoseSuggestionLeftTheCacheTakesNoDecision() throws {
        #expect(try !review.accept(UUID().uuidString.lowercased()))
        #expect(try !review.dismiss(UUID().uuidString.lowercased()))
        #expect(try sent().isEmpty)
    }

    @Test func aSuggestionOfAnActionOrWithALocatorKindThisBuildDoesNotKnowIsOnlyDismissed() throws {
        let action = try hubHas(Self.suggestion(#"{"ids":["\#(Self.item)"]}"#, action: "merge_items"))
        let locator = try hubHas(Self.suggestion(
            Self.create("메모", "note"), evidence: #"[{"v":1,"kind":"hologram_frame","blob":"\#(Self.sha)","frame":3}]"#
        ))

        #expect(try review.shown().cards.map { $0.form == nil } == [true, true])
        #expect(throws: StoreError.self) { try self.review.accept(action) }
        #expect(throws: StoreError.self) { try self.review.accept(locator) }
        #expect(try sent().isEmpty)

        #expect(try review.dismiss(action))
        #expect(try review.dismiss(locator))
        #expect(try sent().map(\.op) == ["suggestion.dismiss", "suggestion.dismiss"])
    }

    // MARK: carry_ink (#17)

    static let old = String(repeating: "0a", count: 32)
    static let new = String(repeating: "0b", count: 32)

    static func file(_ blob: String, _ name: String) -> String {
        #"{"id":"\#(UUID().uuidString.lowercased())","capture_id":"\#(item)","blob_sha256":"\#(blob)","role":"file","original_filename":"\#(name)","cloud_policy":"local_only"}"#
    }

    static func layer(_ pdf: String, _ page: Int, ink: Bool = true, adoptedBy: String? = nil) -> String {
        let id = UUID().uuidString.lowercased()
        let went = adoptedBy.map { #","adopted_by":"\#($0)""# } ?? ""
        return #"{"id":"\#(id)","target_blob_sha256":"\#(pdf)","page_number":\#(page),"author_device_id":"\#(device)","rev":1,"drawing_blob":"\#(sha)","strokes_blob":"\#(sha)","has_ink":\#(ink)\#(went)}"#
    }

    @Test func aCarrySaysHowManyPagesGoAndHowManyHaveHandwritingThereByTheLayersDrawnNow() throws {
        let id = try hubHas(Self.suggestion(#"{"from":"\#(Self.old)","to":"\#(Self.new)"}"#, action: "carry_ink"))
        #expect(try review.shown().card(id)?.carry == InkCarry(from: nil, to: nil, pages: 0, met: 0, isUnsent: false))
        try pull(.attachment, Self.file(Self.old, "week3.pdf"), Self.file(Self.new, "week3 (1).pdf"))
        try pull(
            .annotationLayer, Self.layer(Self.old, 1), Self.layer(Self.old, 1), Self.layer(Self.old, 2), Self.layer(Self.old, 3, ink: false),
            Self.layer(Self.old, 4, adoptedBy: Self.item), Self.layer(Self.old, 5),
            Self.layer(Self.new, 2), Self.layer(Self.new, 5, ink: false), Self.layer(Self.new, 9)
        )

        let card = try #require(try review.shown().card(id))
        #expect(card.carry == InkCarry(from: "week3.pdf", to: "week3 (1).pdf", pages: 3, met: 1, isUnsent: false))
        #expect(card.acceptsAsProposed && card.form?.cells.isEmpty == true)
        #expect(try review.accept(id))
        #expect(try !review.accept(id))
        guard case .acceptSuggestion(let accept)? = try mutations().first else {
            Issue.record("queued no accept")
            return
        }
        #expect(accept.suggestionID == id && accept.edits == nil)

        try answerAll(.applied)
        try pull(.suggestion, Self.suggestion(#"{"from":"\#(Self.old)","to":"\#(Self.new)"}"#, action: "carry_ink", id: id, state: "accepted"))
        let decided = try #require(try review.shown().decided.first)
        #expect(decided.decision == .accepted(nil) && decided.acceptedItemID == nil && decided.carry?.to == "week3 (1).pdf")
    }

    @Test func aCarryToARenditionIsNamedAfterItsFile() throws {
        let slides = String(repeating: "0c", count: 32)
        let id = try hubHas(Self.suggestion(#"{"from":"\#(Self.old)","to":"\#(Self.new)"}"#, action: "carry_ink"))
        try pull(.attachment, Self.file(slides, "week3.pptx"))
        try pull(.artifact, #"{"id":"\#(Self.artifact)","artifact_type":"rendition","subject_ref":"blob:\#(slides)","job_key":"k","pipeline_version":"1","input_hashes":[],"content_blob":"\#(Self.new)","created_at":"2026-03-02T00:00:00.000Z"}"#)

        #expect(try review.shown().card(id)?.carry?.to == "week3.pptx")
    }

    /// The accept may reach the Hub before a save whose files are not up: that one's ink would stay in the old edition alone.
    @Test func aCarrySaysThatHandwritingOfTheOldEditionIsStillOnItsWay() throws {
        let ink = LayerRevision(id: UUID().uuidString.lowercased(), targetBlobSHA256: Self.old, pageNumber: 1, drawingBlob: Self.sha, strokesBlob: Self.sha)
        try store.db.enqueue(.saveLayer(SaveLayer(mutationID: UUID().uuidString.lowercased(), layer: ink, baseStrokes: nil)), state: .held)
        let id = try hubHas(Self.suggestion(#"{"from":"\#(Self.old)","to":"\#(Self.new)"}"#, action: "carry_ink"))
        let back = try hubHas(Self.suggestion(#"{"from":"\#(Self.new)","to":"\#(Self.old)"}"#, action: "carry_ink"))

        #expect(try review.shown().card(id)?.carry?.isUnsent == true)
        #expect(try review.shown().card(back)?.carry?.isUnsent == false)
    }

    @Test func anAcceptOfAPatchThatWouldLeaveItsItemEndingBeforeItStartsIsNotQueued() throws {
        try pull(.item, #"{"id":"\#(Self.item)","kind":"event","schema_version":1,"title":"박람회","starts_at":"2026-03-09T01:00:00.000Z","ends_at":"2026-03-09T03:00:00.000Z","fields":{},"rev":1}"#)
        let id = try hubHas(Self.suggestion(
            #"{"entity":"item","id":"\#(Self.item)","set":{"starts_at":{"from":"2026-03-09T01:00:00.000Z","to":"2026-03-09T04:00:00.000Z"}}}"#,
            action: "patch_item"
        ))

        let card = try #require(try review.shown().card(id))
        #expect(try card.form?.edits([:]) == .invalid(.startsAt, .rangeOrder))
        #expect(card.patchedTitle == "박람회")
        #expect(throws: StoreError.self) { try self.review.accept(id) }
        #expect(try sent().isEmpty)
    }

    // MARK: pairs

    /// #16 PR8 decision 12: each of a pair is decided on its own, and the other says its pair was accepted.
    @Test func aCardWhoseConflictingPairWasAcceptedSaysSoAndAcceptingItDecidesOnlyItself() throws {
        let first = UUID().uuidString.lowercased()
        let second = UUID().uuidString.lowercased()
        try hubHas(Self.suggestion(Self.create("시험 3월 20일", "note"), id: first, conflictsWith: second))
        try hubHas(Self.suggestion(Self.create("시험 3월 27일", "note"), id: second, conflictsWith: first))
        #expect(try review.shown().cards.map(\.pairAccepted) == [false, false])

        try review.accept(second)
        try answerAll(.applied)
        try pull(.suggestion, Self.suggestion(Self.create("시험 3월 27일", "note"), id: second, state: "accepted", conflictsWith: first))

        let shown = try review.shown()
        #expect(shown.cards.map(\.id) == [first])
        #expect(shown.card(first)?.pairAccepted == true)
        #expect(shown.card(first)?.decision == .open)
        #expect(try store.db.outboxRows(in: TransferState.allCases).map { "\($0.op) \($0.entityID)" } == ["suggestion.accept \(second)"])
    }

    @Test func aPairShowsAcceptedWhileThisDevicesAcceptIsOnItsWayAndNotWhileADismissIs() throws {
        let first = UUID().uuidString.lowercased()
        let second = UUID().uuidString.lowercased()
        let third = UUID().uuidString.lowercased()
        try hubHas(Self.suggestion(Self.create("시험 3월 20일", "note"), id: first, conflictsWith: second))
        try hubHas(Self.suggestion(Self.create("시험 3월 27일", "note"), id: second, conflictsWith: first))
        try hubHas(Self.suggestion(Self.create("시험 4월 3일", "note"), id: third, conflictsWith: first))

        try review.accept(second)
        try review.dismiss(first)

        #expect(try review.shown().card(first)?.pairAccepted == true)
        #expect(try review.shown().card(third)?.pairAccepted == false)
    }

    // MARK: captures

    @Test func makingAnItemOfAnUnclassifiedCaptureTakesTheCaptureOutOfTheInboxAtOnceAndTwiceMakesOne() throws {
        let capture = try pull(.capture, Self.capture())
        #expect(try review.shown().captures.map(\.id) == [capture])

        let item = try #require(try review.makeItem(captureID: capture, title: "학생회 공지", kind: .announcement))
        #expect(try review.makeItem(captureID: capture, title: "학생회 공지", kind: .announcement) == nil)

        #expect(try review.shown().captures.isEmpty)
        #expect(try review.shown().seqOf(capture) > 0)
        let queued = try mutations()
        #expect(queued.count == 2)
        guard case .createItem(let create)? = queued.first, case .createRelation(let relate)? = queued.last else {
            Issue.record("queued \(queued)")
            return
        }
        #expect(create.id == item)
        #expect(create.data == ItemData(kind: .announcement, title: "학생회 공지", fields: [:]))
        #expect(relate.id == "item:\(item)|evidence|capture:\(capture)")
        #expect(relate.data == RelationData(from: "item:\(item)", type: .evidence, to: "capture:\(capture)"))

        try answerAll(.applied)
        try pull([
            change(.item, #"{"id":"\#(item)","kind":"announcement","schema_version":1,"title":"학생회 공지","fields":{},"rev":1}"#),
            change(.relation, #"{"id":"item:\#(item)|evidence|capture:\#(capture)","from":"item:\#(item)","type":"evidence","to":"capture:\#(capture)"}"#),
        ])
        #expect(try review.shown().captures.isEmpty)
    }

    @Test func aCaptureWhoseMadeItemWasRefusedIsUnclassifiedAgain() throws {
        let capture = try pull(.capture, Self.capture())
        try review.makeItem(captureID: capture, title: "학생회 공지", kind: .announcement)

        try answerAll(.rejected, reason: .linkTargetMissing)

        #expect(try review.shown().captures.map(\.id) == [capture])
    }

    @Test func anItemIsMadeOnlyOfTheSixKindsACaptureCanBecomeAndWithATitle() throws {
        let capture = try pull(.capture, Self.capture())

        #expect(throws: StoreError.self) { try self.review.makeItem(captureID: capture, title: "과제 2", kind: .assignment) }
        #expect(throws: StoreError.self) { try self.review.makeItem(captureID: capture, title: "  ", kind: .note) }
        #expect(try sent().isEmpty)
        #expect(Review.madeKinds == [.announcement, .course, .event, .note, .opportunity, .organization])
    }

    @Test func aCaptureClassifiedOnlyThroughItsBlobOrAsTheFromOfACachedOrQueuedRelationIsNotMadeIntoAnItem() throws {
        let throughBlob = try pull(.capture, Self.capture(minute: 1))
        let attachment = UUID().uuidString.lowercased()
        try pull(.attachment, #"{"id":"\#(attachment)","capture_id":"\#(throughBlob)","blob_sha256":"\#(Self.sha)","role":"photo","cloud_policy":"local_only"}"#)
        try pull(.relation, #"{"id":"blob:\#(Self.sha)|about|item:\#(Self.item)","from":"blob:\#(Self.sha)","type":"about","to":"item:\#(Self.item)"}"#)
        let asFrom = try pull(.capture, Self.capture(minute: 2))
        try pull(.relation, #"{"id":"capture:\#(asFrom)|about|item:\#(Self.item)","from":"capture:\#(asFrom)","type":"about","to":"item:\#(Self.item)"}"#)
        let queuedFrom = try pull(.capture, Self.capture(minute: 3))
        try store.db.enqueue(.createRelation(CreateRelation(
            mutationID: UUID().uuidString.lowercased(), id: "capture:\(queuedFrom)|about|item:\(Self.item)",
            data: RelationData(from: "capture:\(queuedFrom)", type: .about, to: "item:\(Self.item)")
        )), state: .pending)
        let before = try sent().count

        #expect(try review.shown().captures.isEmpty)
        for capture in [throughBlob, asFrom, queuedFrom] {
            #expect(try review.makeItem(captureID: capture, title: "메모", kind: .note) == nil)
        }
        #expect(try sent().count == before)
    }

    // MARK: what is decided, and the write hook

    /// #16 PR8 decision 12: the cards this device decided are the last 200, the last decided first.
    @Test func ofTheCardsThisDeviceDecidedAtMost200AreKeptTheLastDecidedFirst() throws {
        var ids: [String] = []
        var changes: [Change] = []
        for n in 0...Inbox.shownRows {
            let id = UUID().uuidString.lowercased()
            ids.append(id)
            changes.append(try change(.suggestion, Self.suggestion(Self.create("메모 \(n)", "note"), id: id)))
        }
        try pull(changes)
        for id in ids {
            try review.dismiss(id)
        }
        try answerAll(.applied)
        try pull(try ids.map { try change(.suggestion, Self.suggestion(Self.create("메모", "note"), id: $0, state: "dismissed")) })

        let decided = try review.shown().decided.map(\.id)

        #expect(Inbox.shownRows == 200)
        #expect(decided == Array(ids.reversed().prefix(Inbox.shownRows)))
    }

    @Test func aCardWhoseDecisionHereWasRefusedAndWhichWasDecidedElsewhereIsNotOneThisDeviceDecided() throws {
        let id = try hubHas(Self.suggestion(Self.create("과제 2", "assignment")))
        try review.accept(id)
        try answerAll(.rejected, reason: .schema)
        try pull(.suggestion, Self.suggestion(Self.create("과제 2", "assignment"), id: id, state: "dismissed"))

        let shown = try review.shown()
        #expect(shown.decided.isEmpty)
        #expect(shown.card(id)?.decision == .dismissed)
    }

    /// #16 PR8 decision 7: wrote runs after a call that queued something, and only then.
    @Test func wroteRunsOnlyAfterACallThatQueuedSomething() throws {
        let id = try hubHas(Self.suggestion(Self.create("과제 2", "assignment")))
        let capture = try pull(.capture, Self.capture())

        #expect(try review.accept(id))
        #expect(wrote.count == 1)
        #expect(try !review.accept(id))
        #expect(try !review.dismiss(id))
        #expect(wrote.count == 1)
        #expect(try review.makeItem(captureID: capture, title: "공지", kind: .note) != nil)
        #expect(wrote.count == 2)
        #expect(try review.makeItem(captureID: capture, title: "공지", kind: .note) == nil)
        #expect(try !review.dismiss(UUID().uuidString.lowercased()))
        #expect(wrote.count == 2)
    }

    // MARK: evidence

    @Test func aCardCarriesWhatTheCurrentSnapshotItsWebSnapshotLocatorRestsOnWasFetchedAs() throws {
        try pull(.artifact,
            #"{"id":"1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081","artifact_type":"web_snapshot","subject_ref":"capture:\#(Self.item)","content_blob":"\#(Self.sha)","created_at":"2026-03-02T00:00:00.000Z","fetched":{"final_url":"https://club.example.invalid/old","media_type":"text/html"}}"#,
            #"{"id":"2c3d4e5f-6071-4829-8b3c-4d5e6f708192","artifact_type":"web_snapshot","subject_ref":"capture:\#(Self.item)","content_blob":"\#(Self.sha)","created_at":"2026-03-03T00:00:00.000Z","fetched":{"final_url":"https://club.example.invalid/new","media_type":"text/html"}}"#
        )
        let id = try hubHas(Self.suggestion(
            Self.create("박람회", "event"), evidence: #"[{"v":1,"kind":"web_snapshot","blob":"\#(Self.sha)","url":"https://club.example.invalid/new"}]"#
        ))

        #expect(try review.shown().card(id)?.snapshots[Self.sha]?.finalURL == "https://club.example.invalid/new")
    }

    @Test func aCardCarriesTheCurrentExtractionOfThePageItsEvidenceRestsOnTheNewerOfTwo() throws {
        let older = "3d4e5f60-7182-4930-9c4d-5e6f70819203"
        let newer = "4e5f6071-8293-4a41-8d5e-6f7081920314"
        let body = String(repeating: "ab", count: 32)
        try pull(.artifact,
            #"{"id":"\#(older)","artifact_type":"extraction","subject_ref":"blob:\#(Self.sha)","content_blob":"\#(String(repeating: "cd", count: 32))","created_at":"2026-03-02T00:00:00.000Z"}"#,
            #"{"id":"\#(newer)","artifact_type":"extraction","subject_ref":"blob:\#(Self.sha)","content_blob":"\#(body)","created_at":"2026-03-03T00:00:00.000Z"}"#
        )
        let id = try hubHas(Self.suggestion(
            Self.create("박람회", "event"), evidence: #"[{"v":1,"kind":"web_snapshot","blob":"\#(Self.sha)","url":"https://club.example.invalid/"}]"#
        ))

        #expect(try review.shown().card(id)?.extractions[Self.sha] == Excerpts.Extraction(id: newer, body: body))
    }
}
