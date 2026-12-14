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

    @Test func timesShowInSeoul() {
        #expect(displayZone == "Asia/Seoul")
        #expect(TimeZone(identifier: displayZone) != nil)
    }
}
