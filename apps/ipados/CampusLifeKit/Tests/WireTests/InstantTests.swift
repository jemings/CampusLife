import Foundation
import Testing
import Wire

struct InstantTests {
    @Test(arguments: ["2026-03-02T09:00:00.120Z", "0001-01-01T00:00:00.000Z", "9999-12-31T23:59:59.999Z", "2024-02-29T12:30:45.001Z"])
    func anInstantIsWrittenAsItWasRead(text: String) throws {
        #expect(try Instant(parsing: text).text == text)
    }

    @Test func theEpochIsMillisecondZero() throws {
        #expect(try Instant(parsing: "1970-01-01T00:00:00.001Z").millisecondsSinceEpoch == 1)
        #expect(try Instant(parsing: "1969-12-31T23:59:59.999Z").millisecondsSinceEpoch == -1)
    }

    @Test(arguments: [
        "2026-02-29T00:00:00.000Z", "2026-03-02T09:00:00Z", "2026-03-02T09:00:00.000+09:00",
        "2026-03-02T24:00:00.000Z", "2026-03-02T09:60:00.000Z", "2026-13-02T09:00:00.000Z", "0000-01-01T00:00:00.000Z",
        "2026-03-02 09:00:00.000Z", "2026-03-02T09:00:00.0000Z", "２026-03-02T09:00:00.000Z",
    ])
    func onlyTheContractFormOfARealMomentIsRead(text: String) {
        #expect(throws: (any Error).self) { try Instant(parsing: text) }
    }

    @Test func calendarDatesAndWallTimesAreReadStrictly() throws {
        #expect(try CalendarDate(parsing: "2024-02-29").text == "2024-02-29")
        #expect(throws: (any Error).self) { try CalendarDate(parsing: "2023-02-29") }
        #expect(try WallTime(parsing: "23:59").text == "23:59")
        #expect(throws: (any Error).self) { try WallTime(parsing: "24:00") }
        #expect(throws: (any Error).self) { try WallTime(parsing: "9:00") }
    }

    @Test(arguments: ["2026-03-02T09:00:60.000Z", "1900-02-29T00:00:00.000Z", "2100-02-29T00:00:00.000Z"])
    func leapSecondsAndCenturyLeapDaysAreRefused(text: String) {
        #expect(throws: (any Error).self) { try Instant(parsing: text) }
    }

    @Test func aWallTimeHasAtMostFiftyNineMinutesAndTheFourHundredthYearIsLeap() throws {
        #expect(throws: (any Error).self) { try WallTime(parsing: "12:60") }
        #expect(try CalendarDate(parsing: "2000-02-29").text == "2000-02-29")
    }
}
