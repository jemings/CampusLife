import Testing
import Wire

struct LocatorTests {
    static let sha = String(repeating: "1", count: 64)
    static let recording = "00000000-0000-4000-8000-00000000c0de"

    func mediaTime(_ anchors: [String: JSONValue]) -> [String: JSONValue] {
        anchors.merging(["v": .integer(1), "kind": .string("media_time"), "start_ms": .integer(0), "end_ms": .integer(1)]) { first, _ in first }
    }

    @Test func anUnknownKindKeepsItsBlobWhenItHasOne() throws {
        let locator = try Locator.read([
            "v": .integer(2), "kind": .string("hologram"), "blob": .string(Self.sha), "layer": .string("pencil"),
        ])

        #expect(locator.blob == Self.sha)
    }

    @Test func anUnknownKindWithoutABlobHasNone() throws {
        #expect(try Locator.read(["v": .integer(1), "kind": .string("hologram")]).blob == nil)
    }

    @Test func handwritingNamesItsLayerAndTheStrokesItHad() throws {
        let layer = "00000000-0000-4000-8000-0000000001a1"
        let strokes = String(repeating: "2", count: 64)
        let locator = try Locator.read([
            "v": .integer(1), "kind": .string("annotation"), "blob": .string(Self.sha), "page": .integer(3),
            "layer": .string(layer), "strokes": .string(strokes),
        ])

        #expect(locator == .annotation(blob: Self.sha, page: 3, layer: layer, strokes: strokes, box: nil))
        #expect(locator.blob == Self.sha)
    }

    @Test func aMediaTimeIsAnchoredToItsCaptureOrToItsBlob() throws {
        let onCapture = try Locator.read(mediaTime(["capture": .string(Self.recording)]))
        let onBlob = try Locator.read(mediaTime(["blob": .string(Self.sha)]))

        #expect(onCapture == .mediaTime(anchor: .capture(Self.recording), startMs: 0, endMs: 1))
        #expect(onCapture.blob == nil)
        #expect(onBlob == .mediaTime(anchor: .blob(Self.sha), startMs: 0, endMs: 1))
        #expect(onBlob.blob == Self.sha)
    }

    @Test func aMediaTimeWithBothAnchorsOrWithNeitherDoesNotRead() {
        #expect(throws: WireFormatError.self) {
            try Locator.read(mediaTime(["capture": .string(Self.recording), "blob": .string(Self.sha)]))
        }
        #expect(throws: WireFormatError.self) { try Locator.read(mediaTime([:])) }
    }
}
