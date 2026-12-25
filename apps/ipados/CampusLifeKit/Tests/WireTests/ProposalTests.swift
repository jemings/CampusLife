import Foundation
import Testing
import Wire

/// A Suggestion's proposal read for its action, as Android's wire/ProposalTest reads the contract's fixtures, and what
/// a web_snapshot Artifact says of its fetch (Android's snapshotsOf).
struct ProposalTests {
    static let fixtures = URL(filePath: "../../../../../packages/api-contracts/fixtures/", directoryHint: .isDirectory, relativeTo: URL(filePath: #filePath))
        .standardizedFileURL

    static func suggestion(_ path: URL) throws -> Suggestion {
        try Suggestion.read(WireJSON.decode([String: JSONValue].self, from: Data(contentsOf: path)))
    }

    static func suggestions(_ kind: String) throws -> [URL] {
        let folder = fixtures.appending(path: "\(kind)/suggestion/suggestion", directoryHint: .isDirectory)
        return try FileManager.default.contentsOfDirectory(atPath: folder.path).sorted().map { folder.appending(path: $0) }
    }

    static func kind(_ proposal: Proposal) -> String {
        switch proposal {
        case .newItem: "create_item"
        case .itemPatch: "patch_item"
        case .newRelation: "add_relation"
        case .inkCarry: "carry_ink"
        case .unknown: "unknown"
        }
    }

    @Test func eachValidAndForwardSuggestionOfAKnownActionReadsAsItsTypedProposal() throws {
        var read = 0
        for path in try Self.suggestions("valid") + Self.suggestions("forward") {
            let suggestion = try Self.suggestion(path)
            guard ["create_item", "patch_item", "add_relation", "carry_ink"].contains(suggestion.action) else { continue }
            #expect(Self.kind(suggestion.proposal()) == suggestion.action, "\(path.lastPathComponent)")
            read += 1
        }

        #expect(read >= 10)
    }

    /// The Hub sends an action only once the apps that know it are out: one it accepts is not to be dismissed alone here.
    @Test func eachActionTheContractKnowsCanBeAccepted() throws {
        for path in try Self.suggestions("valid") {
            #expect(try Self.suggestion(path).acceptable, "\(path.lastPathComponent)")
        }
    }

    @Test func anActionThisBuildDoesNotKnowReadsAsUnknownAndKeepsWhatWasProposed() throws {
        let suggestion = try Self.suggestion(Self.fixtures.appending(path: "forward/suggestion/suggestion/action_unknown.json"))

        #expect(suggestion.proposal() == .unknown(action: "merge_items", json: suggestion.proposed))
    }

    @Test func aCarryReadsBothPDFsAndOneWithoutItsTargetIsOnlyDismissed() throws {
        let carry = try Self.suggestion(Self.fixtures.appending(path: "valid/suggestion/suggestion/carry_ink.json"))
        guard case .string(let from)? = carry.proposed["from"], case .string(let to)? = carry.proposed["to"] else {
            Issue.record("the fixture names no two PDFs")
            return
        }
        #expect(from != to && carry.proposal() == .inkCarry(from: from, to: to))
        let form = try #require(AcceptForm.of(carry, zone: .gmt))
        #expect(form.cells.isEmpty, "there is nothing to change in it")

        let broken = Proposal.read(action: "carry_ink", proposed: ["from": .string(from)])
        #expect(broken == .unknown(action: "carry_ink", json: ["from": .string(from)]))
    }

    @Test func aPatchProposalReadsItsItemAndSetKeysACreateItsKind() throws {
        let patch = try Self.suggestion(Self.fixtures.appending(path: "valid/suggestion/suggestion/patch_due_date.json")).proposal()
        let create = try Self.suggestion(Self.fixtures.appending(path: "valid/suggestion/suggestion/create_assignment.json")).proposal()

        guard case .itemPatch(let id, let set) = patch, case .newItem(let item) = create else {
            Issue.record("read as \(patch) and \(create)")
            return
        }
        #expect(id == "16fd2706-8baf-433b-82eb-8c7fada847da")
        #expect(Set(set.keys) == ["due_at"])
        #expect(set["due_at"]?.to == .string("2026-03-23T14:59:00.000Z"))
        #expect(item.kind == .assignment)
    }

    @Test func aSuggestionReadsItsPairAndTheItemAcceptingMade() throws {
        let made = try Self.suggestion(Self.fixtures.appending(path: "valid/suggestion/suggestion/accepted_with_created_item.json"))

        #expect(made.state == .accepted)
        #expect(made.createdItemID != nil)
        #expect(try Self.suggestion(Self.fixtures.appending(path: "valid/suggestion/suggestion/create_event.json")).conflictsWith == [])
    }

    @Test func eachBlobsSnapshotIsTheOneOfItsCurrentArtifact() throws {
        let sha = String(repeating: "ab", count: 32)
        func snapshot(_ id: String, _ url: String, _ createdAt: String) -> [String: JSONValue] {
            [
                "id": .string(id), "artifact_type": .string("web_snapshot"), "content_blob": .string(sha),
                "created_at": .string(createdAt), "fetched": .object(["final_url": .string(url), "media_type": .string("text/html")]),
            ]
        }
        let older = snapshot("1b2c3d4e-5f60-4718-9a2b-3c4d5e6f7081", "https://club.example.invalid/old", "2026-03-02T00:00:00.000Z")
        let newer = snapshot("2c3d4e5f-6071-4829-8b3c-4d5e6f708192", "https://club.example.invalid/new", "2026-03-03T00:00:00.000Z")
        let extraction: [String: JSONValue] = ["artifact_type": .string("extraction"), "content_blob": .string(sha)]

        let snapshots = Snapshot.of([newer, older, extraction])

        #expect(snapshots == [
            sha: Snapshot(finalURL: "https://club.example.invalid/new", mediaType: "text/html", fetchedAt: try Instant(parsing: "2026-03-03T00:00:00.000Z")),
        ])
    }
}
