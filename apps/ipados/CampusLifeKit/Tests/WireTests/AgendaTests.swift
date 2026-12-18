import Testing
import Wire

struct AgendaTests {
    @Test func anItemIsDoneWhenItIsCompletedOrCancelledAsTheHubsPlannerSays() {
        #expect(Agenda.done == [.completed, .cancelled])
    }

    @Test func aRangeOfDatesCannotEndBeforeItStarts() throws {
        let first = try CalendarDate(parsing: "2026-04-02")
        let last = try CalendarDate(parsing: "2026-04-01")

        #expect(throws: WireFormatError.self) { try DateRange(first: first, last: last) }
    }
}
