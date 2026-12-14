import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The text of a file, by #76 PR3's rule: at most 1 MiB of the extraction body is read, UTF-8 that does not decode is
/// not text, and the text is shown block by block.
struct ExtractionTextTests {
    static let blob = String(repeating: "1", count: 64)

    static func block(_ index: Int, _ text: String?, slide: Int? = nil) -> [String: JSONValue] {
        var ref: [String: JSONValue] = ["v": .integer(1), "kind": .string("document"), "blob": .string(blob)]
        if let slide {
            ref = ["v": .integer(1), "kind": .string("slide"), "blob": .string(blob), "slide": .integer(Int64(slide))]
        }
        var block: [String: JSONValue] = [
            "id": .string(String(repeating: String(index % 10), count: 64)), "block_type": .string("paragraph"),
            "refs": .array([.object(ref)]),
        ]
        block["text"] = text.map(JSONValue.string)
        return block
    }

    static func body(_ blocks: [[String: JSONValue]]) throws -> Data {
        try WireJSON.encode([
            "v": JSONValue.integer(1), "blob": .string(blob),
            "extractor": .object(["id": .string("pptx"), "version": .string("1"), "params": .object([:])]),
            "blocks": .array(blocks.map(JSONValue.object)),
        ] as [String: JSONValue])
    }

    func file(_ data: Data) throws -> URL {
        let url = FileManager.default.temporaryDirectory.appending(path: "extraction-\(UUID().uuidString)", directoryHint: .notDirectory)
        try data.write(to: url)
        return url
    }

    @Test func theBlocksWithTextShowInTheirOrder() throws {
        let text = try #require(try ExtractionText.read(file(Self.body([
            Self.block(0, "트리와 순회"), Self.block(1, nil), Self.block(2, "전위 \"순회\" ] } {"),
        ]))))

        #expect(text.blocks.map(\.text) == ["트리와 순회", "전위 \"순회\" ] } {"])
        #expect(text.blocks.map(\.type) == ["paragraph", "paragraph"])
        #expect(!text.cut)
    }

    @Test func aBodyPastTheReadBytesShowsTheBlocksReadWholeBeforeTheCut() throws {
        let line = String(repeating: "가", count: 1_000)
        let blocks = (0..<600).map { Self.block($0, "\($0) \(line)") }
        let data = try Self.body(blocks)
        #expect(data.count > ExtractionText.readBytes)

        let text = try #require(try ExtractionText.read(file(data)))

        #expect(text.cut)
        #expect(!text.blocks.isEmpty)
        #expect(text.blocks.count < 600)
        #expect(text.blocks.enumerated().allSatisfy { $0.element.text == "\($0.offset) \(line)" })
    }

    @Test func bytesThatAreNotUTF8AreNotText() throws {
        var data = try Self.body([Self.block(0, "트리")])
        let at = try #require(data.range(of: Data("트리".utf8)))
        data[at.lowerBound] = 0xFF

        #expect(try ExtractionText.read(file(data)) == nil)
    }

    @Test func aBodyWithoutBlocksIsNotAnExtractionsText() throws {
        #expect(try ExtractionText.read(file(Data("{\"v\": 1}".utf8))) == nil)
        #expect(try ExtractionText.read(file(Data("[1, 2]".utf8))) == nil)
        #expect(try ExtractionText.read(file(Data("%PDF-1.7".utf8))) == nil)
    }

    @Test func theLastSlideIsTheGreatestSlideABlockCitesAndUnknownOnceTheBodyIsCut() throws {
        let whole = try #require(try ExtractionText.read(file(Self.body([
            Self.block(0, "1", slide: 1), Self.block(1, "3", slide: 3), Self.block(2, "2", slide: 2),
        ]))))
        #expect(whole.lastSlide == 3)

        let none = try #require(try ExtractionText.read(file(Self.body([Self.block(0, "문서")]))))
        #expect(none.lastSlide == nil)

        let line = String(repeating: "가", count: 1_000)
        let cut = try #require(try ExtractionText.read(file(Self.body((0..<600).map { Self.block($0, line, slide: $0 + 1) }))))
        #expect(cut.cut)
        #expect(cut.lastSlide == nil)
    }
}
