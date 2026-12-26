import Foundation
import Testing
import Wire

/// The Mutations the kit makes from outside Wire (#16 PR8 "Wire에서 kit가 만들 수 없는 타입") go out as the contract's
/// mutation shapes.
struct MutationInitTests {
    static let record = "9d8e7f6a-5b4c-4d3e-8f2a-1b0c9d8e7f6a"
    static let suggestion = "16fd2706-8baf-433b-82eb-8c7fada847da"
    static let mutation = "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a21"

    func members(_ mutation: Mutation) throws -> [String: JSONValue] {
        try WireJSON.decode([String: JSONValue].self, from: WireJSON.encode(mutation))
    }

    @Test func aResolveKeepingEveryValueHasNoSet() throws {
        let resolve = ResolveConflict(mutationID: Self.mutation, conflictRecordID: Self.record, entity: .item)

        #expect(try members(.resolveConflict(resolve)) == [
            "op": .string("conflict.resolve"), "mutation_id": .string(Self.mutation), "conflict_record_id": .string(Self.record),
            "entity": .string("item"),
        ])
    }

    @Test func aResolveTakingAValueSetsItFromWhatWasSeen() throws {
        let set = ["body": SetEntry(seen: .textHash(nil), to: .string("본문"))]
        let resolve = ResolveConflict(mutationID: Self.mutation, conflictRecordID: Self.record, entity: .item, set: set)

        #expect(try members(.resolveConflict(resolve))["set"] == .object(["body": .object(["from_hash": .null, "to": .string("본문")])]))
    }

    @Test func aRelationAndTheSuggestionDecisionsGoOutAsTheContractShapesThem() throws {
        let relation = CreateRelation(
            mutationID: Self.mutation, id: "attachment:a|about|item:b",
            data: RelationData(from: "attachment:a", type: .about, to: "item:b")
        )
        let relationMembers = try members(.createRelation(relation))
        #expect(relationMembers["op"] == .string("create"))
        #expect(relationMembers["entity"] == .string("relation"))
        #expect(relationMembers["data"] == .object(["from": .string("attachment:a"), "type": .string("about"), "to": .string("item:b")]))

        let accept = AcceptSuggestion(mutationID: Self.mutation, suggestionID: Self.suggestion)
        #expect(try members(.acceptSuggestion(accept)) == [
            "op": .string("suggestion.accept"), "mutation_id": .string(Self.mutation), "suggestion_id": .string(Self.suggestion),
        ])
        let edited = AcceptSuggestion(mutationID: Self.mutation, suggestionID: Self.suggestion, edits: ["title": .string("고친 제목")])
        #expect(try members(.acceptSuggestion(edited))["edits"] == .object(["title": .string("고친 제목")]))

        let dismiss = DismissSuggestion(mutationID: Self.mutation, suggestionID: Self.suggestion)
        #expect(try members(.dismissSuggestion(dismiss)) == [
            "op": .string("suggestion.dismiss"), "mutation_id": .string(Self.mutation), "suggestion_id": .string(Self.suggestion),
        ])
    }

    @Test func aRecallGoesOutAsTheContractShapesIt() throws {
        let at = "2026-03-04T01:00:00.000Z"
        let data = RecallData(itemID: Self.record, rating: .hard, at: try Instant(parsing: at))

        #expect(try members(.createRecall(CreateRecall(mutationID: Self.mutation, id: Self.suggestion, data: data))) == [
            "op": .string("create"), "entity": .string("recall"), "mutation_id": .string(Self.mutation), "id": .string(Self.suggestion),
            "data": .object(["item_id": .string(Self.record), "rating": .string("hard"), "at": .string(at)]),
        ])
    }

    @Test func theOpsOfHandwritingGoOutAsTheContractShapesThem() throws {
        let revision = LayerRevision(id: "l", targetBlobSHA256: "t", pageNumber: 3, drawingBlob: "d", strokesBlob: "s")
        let first = try members(.saveLayer(SaveLayer(mutationID: Self.mutation, layer: revision, baseStrokes: nil)))
        #expect(first == [
            "op": .string("layer.save"), "mutation_id": .string(Self.mutation), "base_strokes": .null,
            "layer": .object([
                "id": .string("l"), "target_blob_sha256": .string("t"), "page_number": .integer(3), "drawing_blob": .string("d"),
                "strokes_blob": .string("s"),
            ]),
        ])
        #expect(try members(.adoptLayer(AdoptLayer(mutationID: Self.mutation, sourceID: "a", id: "b"))) == [
            "op": .string("layer.adopt"), "mutation_id": .string(Self.mutation), "source_id": .string("a"), "id": .string("b"),
        ])
        let resolve = ResolveLayer(
            mutationID: Self.mutation, siblingID: "b", siblingStrokes: "2", originalID: "a", originalStrokes: "1", keep: .sibling
        )
        #expect(try members(.resolveLayer(resolve)) == [
            "op": .string("layer.resolve"), "mutation_id": .string(Self.mutation), "sibling_id": .string("b"),
            "sibling_strokes": .string("2"), "original_id": .string("a"), "original_strokes": .string("1"), "keep": .string("sibling"),
        ])
    }

    /// Saving a layer without saying what the drawing was made from is not a first save.
    @Test func aSaveWithoutBaseStrokesDoesNotRead() throws {
        let first = try ArtifactBodyTests.fixture("valid/mutation/mutation/layer_save_first.json")
        guard case .saveLayer(let save) = try WireJSON.decode(Mutation.self, from: first) else {
            Issue.record("layer.save did not read as one")
            return
        }
        #expect(save.baseStrokes == nil)

        let without = try ArtifactBodyTests.fixture("invalid/mutation/mutation/layer_save_without_base_strokes.json")
        #expect(throws: (any Error).self) { try WireJSON.decode(Mutation.self, from: without) }
    }

    @Test func timesShowInSeoul() {
        #expect(displayZone == "Asia/Seoul")
        #expect(TimeZone(identifier: displayZone) != nil)
    }
}
