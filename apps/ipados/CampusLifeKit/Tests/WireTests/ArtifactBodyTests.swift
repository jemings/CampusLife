import Foundation
import Testing

@testable import Wire

/// artifact/body as the app reads a lecture_note and a transcript (#16 PR8d decision 2): the whole body at once, the
/// warnings after the blocks as the Hub stores them, the open values by name, and nothing past 1 MiB.
struct ArtifactBodyTests {
    static let fixtures = URL(filePath: "../../../../../packages/api-contracts/fixtures/", directoryHint: .isDirectory, relativeTo: URL(filePath: #filePath))

    static func fixture(_ path: String) throws -> Data {
        try Data(contentsOf: fixtures.appending(path: path))
    }

    static func files(_ directory: String) throws -> [String] {
        try FileManager.default.contentsOfDirectory(atPath: fixtures.appending(path: directory).path)
            .filter { $0.hasSuffix(".json") }.sorted().map { "\(directory)/\($0)" }
    }

    /// Every body fixture, valid and forward, of the kinds the app reads.
    static let bodies: [String] = (try? [
        "valid/artifact/body", "valid/artifact/lecture_note", "valid/artifact/transcript", "forward/artifact/body",
    ].flatMap(files)) ?? []

    @Test func thereAreBodyFixtures() {
        #expect(Self.bodies.count >= 13)
    }

    @Test(arguments: bodies)
    func everyBodyFixtureReadsWithAllItsBlocks(_ path: String) throws {
        let data = try Self.fixture(path)
        let json = try WireJSON.decode([String: JSONValue].self, from: data)
        guard case .array(let blocks)? = json["blocks"] else {
            Issue.record("\(path) has no blocks")
            return
        }

        let body = try ArtifactBody.read(data)

        #expect(body.blocks.count == blocks.count)
        for (read, written) in zip(body.blocks, blocks) {
            guard case .object(let members) = written, case .array(let refs)? = members["refs"] else { continue }
            #expect(.string(read.id) == members["id"])
            #expect(.string(read.type) == members["block_type"])
            #expect(read.refs.count == refs.count)
        }
    }

    @Test func aSessionNoteKeepsItsBlocksRefsAndTheWarningAfterThem() throws {
        // The Hub stores the body with its keys sorted, warnings last: a reader that stops at the blocks loses them.
        let stored = try Self.canonical(Self.fixture("valid/artifact/lecture_note/session_note.json"))
        let text = String(decoding: stored, as: UTF8.self)
        #expect(text.range(of: "\"warnings\"")!.lowerBound > text.range(of: "\"blocks\"")!.lowerBound)

        let body = try ArtifactBody.read(stored)

        #expect(body.blocks.map(\.type) == ["heading", "paragraph", "paragraph", "question", "quiz"])
        try #require(body.blocks.count == 5)
        #expect(body.blocks[0].text == "연결 리스트: 삽입과 삭제")
        #expect(body.blocks[0].payload == ["level": .integer(1)])
        #expect(body.blocks[0].refs == [.slide(blob: "40df226e7f269f96a7576d4ff2506ebb7fd15d383a20cab6e49333c95131cc34", slide: 3, shape: nil)])
        #expect(body.blocks[1].refs.first == .mediaTime(anchor: .capture("6ba7b810-9dad-41d1-80b4-00c04fd430c8"), startMs: 6200, endMs: 14800))
        #expect(body.blocks[2].refs.isEmpty)
        #expect(body.blocks[4].payload?["answer"] == .integer(0))
        #expect(body.warnings == [ArtifactBody.Warning(code: "inputs_excluded", count: 2)])
    }

    @Test func aBodyWithoutWarningsHasNone() throws {
        let body = try ArtifactBody.read(Self.fixture("valid/artifact/lecture_note/from_one_segment.json"))

        #expect(body.warnings.isEmpty)
        #expect(body.blocks.count == 1)
    }

    @Test func aTranscriptsBlocksRestOnItsSegment() throws {
        let body = try ArtifactBody.read(Self.fixture("valid/artifact/transcript/three_paragraphs.json"))
        let segment = "1b0df538e72bcb5f9e75a2860fa21a53a39307e35f01dacd5781e63f99f17dc1"

        #expect(body.blocks.map(\.refs) == [
            [.mediaTime(anchor: .blob(segment), startMs: 0, endMs: 6200)],
            [.mediaTime(anchor: .blob(segment), startMs: 6200, endMs: 14800)],
            [.mediaTime(anchor: .blob(segment), startMs: 14800, endMs: 15600), .mediaTime(anchor: .blob(segment), startMs: 15600, endMs: 19000)],
        ])
    }

    @Test func anUnknownBlockTypeAndLocatorKindComeByName() throws {
        let type = try ArtifactBody.read(Self.fixture("forward/artifact/body/unknown_block_type.json"))
        #expect(type.blocks.first?.type == "formula")
        #expect(type.blocks.first?.text == "요약")

        let kind = try ArtifactBody.read(Self.fixture("forward/artifact/body/unknown_locator_kind.json"))
        try #require(kind.blocks.count == 3)
        guard case .unknown(let name, _)? = kind.blocks[1].refs.last else {
            Issue.record("the annotation Locator was not kept: \(kind.blocks[1].refs)")
            return
        }
        #expect(name == "annotation")
    }

    @Test func aWarningKeepsItsCodeAndAnIntegerCountOnly() throws {
        let body = try ArtifactBody.read(Data("""
            {"blocks": [], "v": 1, "warnings": [
              {"code": "inputs_unprocessed", "payload": {"count": 3}},
              {"code": "something_new", "payload": {"count": 1, "why": "x"}},
              {"code": "citations_refused", "payload": {}},
              {"code": "blocks_refused", "payload": {"count": true}},
              {"code": "inputs_excluded"}
            ]}
            """.utf8))

        #expect(body.warnings == [
            .init(code: "inputs_unprocessed", count: 3), .init(code: "something_new", count: 1),
            .init(code: "citations_refused", count: nil), .init(code: "blocks_refused", count: nil),
            .init(code: "inputs_excluded", count: nil),
        ])
    }

    @Test func aBodyOfOneMebibyteReadsAndOneByteMoreDoesNot() throws {
        let head = Data(#"{"blocks": [], "v": 1}"#.utf8)
        let padded = head + Data(repeating: UInt8(ascii: " "), count: ArtifactBody.maxBytes - head.count)
        #expect(padded.count == 1 << 20)
        #expect(try ArtifactBody.read(padded).blocks.isEmpty)

        #expect(throws: WireFormatError.self) {
            try ArtifactBody.read(padded + Data(" ".utf8))
        }
    }

    @Test func aBodyThatIsNoArtifactBodyDoesNotRead() {
        let broken = [
            #"[]"#,
            #"{"v": 1}"#,
            #"{"blocks": [{"block_type": "paragraph", "refs": []}]}"#,
            #"{"blocks": [{"id": "a", "refs": []}]}"#,
            #"{"blocks": [{"id": "a", "block_type": "paragraph"}]}"#,
            #"{"blocks": [{"id": "a", "block_type": "paragraph", "text": 1, "refs": []}]}"#,
            #"{"blocks": [{"id": "a", "block_type": "paragraph", "refs": [{"v": 1, "kind": "pdf_page"}]}]}"#,
            #"{"blocks": [], "warnings": {}}"#,
            #"{"blocks": [], "warnings": [{"payload": {"count": 1}}]}"#,
            "not json",
        ]
        for json in broken {
            #expect(throws: (any Error).self, "\(json)") {
                try ArtifactBody.read(Data(json.utf8))
            }
        }
    }

    /// data with its object keys sorted, as the Hub's canonical_json stores a body.
    static func canonical(_ data: Data) throws -> Data {
        let value = try JSONSerialization.jsonObject(with: data)
        return try JSONSerialization.data(withJSONObject: value, options: [.sortedKeys])
    }
}
