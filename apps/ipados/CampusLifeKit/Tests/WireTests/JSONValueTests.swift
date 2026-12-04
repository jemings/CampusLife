import Foundation
import Testing
import Wire

struct JSONValueTests {
    func roundTrip(_ text: String) throws -> String {
        let value = try WireJSON.decode(JSONValue.self, from: Data(text.utf8))
        return String(decoding: try WireJSON.encode(value), as: UTF8.self)
    }

    @Test func integersPastTwoToTheFiftyThirdKeepEveryDigit() throws {
        let text = "[9007199254740993,-9223372036854775808,9223372036854775807]"
        #expect(try roundTrip(text) == text)
    }

    @Test func anAbsentMemberAndANullMemberStayApart() throws {
        #expect(try roundTrip(#"{"a":null}"#) == #"{"a":null}"#)
        #expect(try roundTrip("{}") == "{}")
    }

    @Test func numbersWithAFractionKeepTheirDecimalValue() throws {
        let value = try WireJSON.decode(JSONValue.self, from: Data("[0.1,2.5,-0.25,3]".utf8))
        #expect(value == .array([.number(0.1), .number(2.5), .number(-0.25), .integer(3)]))
        #expect(try roundTrip("[0.1,2.5,-0.25,3]") == "[0.1,2.5,-0.25,3]")
    }

    @Test func stringsKeepTheirCodePointsNormalizationAndAllAndPairsOutsideTheBMP() throws {
        let decomposed = "\u{1100}\u{1161}\u{11A8}"
        let text = "[\"\(decomposed)\",\"\u{1F600}\"]"
        let back = try WireJSON.decode(JSONValue.self, from: Data(try roundTrip(text).utf8))
        guard case .array(let members) = back, case .string(let first) = members[0], case .string(let second) = members[1] else {
            Issue.record("expected two strings, got \(back)")
            return
        }
        #expect(Array(first.unicodeScalars) == Array(decomposed.unicodeScalars))
        #expect(Array(second.unicodeScalars) == ["\u{1F600}"])
    }
}
