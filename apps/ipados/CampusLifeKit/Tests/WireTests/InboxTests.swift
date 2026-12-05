import Testing
import Wire

struct InboxTests {
    static let capture = "00000000-0000-4000-8000-000000000001"
    static let layer = "00000000-0000-4000-8000-000000000099"

    @Test func rowsOfAnEntityThisBuildDoesNotKnowAreLeftOut() throws {
        let capture: [String: JSONValue] = [
            "id": .string(Self.capture),
            "device_id": .string("00000000-0000-4000-8000-00000000000d"),
            "created_at": .string("2026-03-02T00:30:00.000Z"),
            "origin": .object(["type": .string("share")]),
        ]
        let rows = [
            CachedEntity(entity: .capture, id: Self.capture, rev: 1, data: capture),
            CachedEntity(entity: EntityName(rawValue: "annotation_layer"), id: Self.layer, rev: 2, data: ["id": .string(Self.layer)]),
        ]

        #expect(try Inbox(rows: rows).captures.map(\.id) == [Self.capture])
    }
}
