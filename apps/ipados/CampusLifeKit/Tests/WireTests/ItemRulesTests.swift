import Foundation
import Testing
import Wire

/// The rules an Item row keeps that a user's pick can break (#16 PR8 decision 3), case for case with Android's
/// AcceptFormTest and the contract's schemas.
struct ItemRulesTests {
    static let schemas = URL(filePath: "../../../../../packages/api-contracts/schemas/", directoryHint: .isDirectory, relativeTo: URL(filePath: #filePath))
        .standardizedFileURL

    static func event(_ members: [String: JSONValue] = [:], fields: [String: JSONValue] = [:]) -> [String: JSONValue] {
        var row: [String: JSONValue] = [
            "id": .string("6ba7b810-9dad-41d1-80b4-00c04fd430c8"), "kind": .string("event"), "schema_version": .integer(1),
            "title": .string("박람회"), "fields": .object(fields), "rev": .integer(1),
        ]
        row.merge(members) { _, given in given }
        return row
    }

    static func on(_ date: String, _ zone: String = "Asia/Seoul") -> JSONValue {
        .object(["date": .string(date), "tz": .string(zone)])
    }

    @Test func aRowKeepingEveryRuleBreaksNone() {
        #expect(ItemRules.violations(Self.event()) == [])
        #expect(ItemRules.violations(Self.event([
            "starts_at": .string("2026-03-09T01:00:00.000Z"), "ends_at": .string("2026-03-09T01:00:00.000Z"),
        ], fields: ["url": .string("https://club.example.invalid/fair"), "category": .string("robotics_club")])) == [])
    }

    @Test func aURLIsHTTPWithNoSpaceOrControlCharacter() {
        for url in [
            "example.com", "ftp://club.example.invalid", "https://", "https://club.example.invalid/a b",
            "https://club.example.invalid/가\u{3000}나", "https://club.example.invalid/a\u{FEFF}b", "https://club.example.invalid/\u{85}",
            "https://club.example.invalid/\u{7}",
        ] {
            #expect(ItemRules.violations(Self.event(fields: ["url": .string(url)])) == [.url], "\(url)")
        }
        #expect(ItemRules.violations(Self.event(fields: ["url": .string("http://club.example.invalid/가나")])) == [])
    }

    @Test func aCategoryIsAnOpenName() {
        for category in ["세미나", "Seminar", "_x", "a1", "caf\u{e9}"] {
            #expect(ItemRules.violations(Self.event(fields: ["category": .string(category)])) == [.openName], "\(category)")
        }
        #expect(ItemRules.violations(Self.event(fields: ["category": .string("lab_meeting")])) == [])
    }

    @Test func anEndNeedsAStart() {
        #expect(ItemRules.violations(Self.event(["ends_at": .string("2026-03-09T04:00:00.000Z")])) == [.endsNeedStart])
    }

    @Test func anEndIsNotBeforeItsStartAndTwoLocalDatesCompareByTheirDates() {
        let starts = "2026-03-09T01:00:00.000Z"
        #expect(ItemRules.violations(Self.event(["starts_at": .string(starts), "ends_at": .string("2026-03-09T00:00:00.000Z")])) == [.rangeOrder])
        let allDay: [String: JSONValue] = ["all_day": .bool(true), "starts_at": Self.on("2026-05-15", "America/New_York")]
        var same = allDay
        same["ends_at"] = Self.on("2026-05-15")
        var before = allDay
        before["ends_at"] = Self.on("2026-05-14")
        #expect(ItemRules.violations(Self.event(same)) == [])
        #expect(ItemRules.violations(Self.event(before)) == [.rangeOrder])
    }

    @Test func everyDateFollowsAllDay() {
        #expect(ItemRules.violations(Self.event(["all_day": .bool(true), "starts_at": .string("2026-03-09T01:00:00.000Z")])) == [.datesFollowAllDay])
        #expect(ItemRules.violations(Self.event(["all_day": .bool(false), "due_at": Self.on("2026-03-09")])) == [.datesFollowAllDay])
        #expect(ItemRules.violations(Self.event(["due_at": Self.on("2026-03-09")])) == [.datesFollowAllDay])
    }

    @Test func eachFieldHasTheTypeItsKindGivesIt() {
        #expect(ItemRules.violations(Self.event(fields: ["category": .integer(3)])) == [.fieldsOfKind])
        var notAnObject = Self.event()
        notAnObject["fields"] = .array([])
        #expect(ItemRules.violations(notAnObject) == [.fieldsOfKind])
        var unknownKind = Self.event(fields: ["category": .integer(3)])
        unknownKind["kind"] = .string("hologram")
        #expect(ItemRules.violations(unknownKind) == [])
    }

    @Test func severalRulesBrokenAreAllNamedInOrder() {
        let row = Self.event(["ends_at": .string("2026-03-09T04:00:00.000Z")], fields: ["url": .string("x"), "category": .string("X")])
        #expect(ItemRules.violations(row) == [.url, .openName, .endsNeedStart])
    }

    /// ECMA-262 WhiteSpace and LineTerminator, what the contract's \s matches: the Zs category, U+0009 to U+000D and
    /// U+FEFF, U+2028 and U+2029.
    @Test func aSpaceIsWhatTheContractsBackslashSMatches() throws {
        for value in UInt32(0)...0xFFFF {
            guard let scalar = Unicode.Scalar(value) else { continue }
            let ecma = scalar.properties.generalCategory == .spaceSeparator || (0x09...0x0D).contains(value)
                || [0xFEFF, 0x2028, 0x2029].contains(value)
            #expect(ItemRules.isECMASpace(scalar) == ecma, "U+\(String(value, radix: 16))")
        }
    }

    /// The patterns the rules are written from are still the contract's.
    @Test func theContractStillStatesThePatternsTheRulesFollow() throws {
        let capture = try JSONSerialization.jsonObject(with: Data(contentsOf: Self.schemas.appending(path: "capture/capture.json"))) as? [String: Any]
        let url = ((capture?["properties"] as? [String: Any])?["url"] as? [String: Any])?["pattern"] as? String
        #expect(url == #"^https?://[^\s\u0000-\u001f\u007f-\u009f]+$"#)
        let openName = try JSONSerialization.jsonObject(with: Data(contentsOf: Self.schemas.appending(path: "common/open_name.json"))) as? [String: Any]
        #expect(openName?["pattern"] as? String == "^[a-z][a-z_]*$")
    }
}
