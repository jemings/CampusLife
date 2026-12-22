import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The "할 일" list of #117 decision 3, on Wednesday 2026-03-04 in Seoul: the week runs to Sunday 2026-03-08; case for
/// case with Android's AgendaListTest.
final class AgendaListTests {
    static let course = "0b6c8f2e-3d4a-4e5b-9c6d-7e8f9a0b1c2d"

    let wednesday = try! CalendarDate(parsing: "2026-03-04")
    private var made = 0

    @Test func anInstantFallsOnItsDayInSeoulSo1500ZIsTheNextDay() throws {
        let list = try of(
            try task("어제 끝", due: #""2026-03-03T14:59:59.999Z""#),
            try task("오늘 0시", due: #""2026-03-03T15:00:00.000Z""#),
            try task("오늘 끝", due: #""2026-03-04T14:59:59.999Z""#),
            try task("내일 0시", due: #""2026-03-04T15:00:00.000Z""#)
        )

        #expect(titles(list) == [.past: ["어제 끝"], .today: ["오늘 0시", "오늘 끝"], .thisWeek: ["내일 0시"]])
    }

    @Test func thisWeekIsTomorrowToSundayAndAnAllDayDateIsItsOwnDateWhateverItsZone() throws {
        let list = try of(
            try task("일요일", due: date("2026-03-08")),
            try task("월요일", due: date("2026-03-09")),
            try task("다른 zone의 일요일", due: date("2026-03-08", "America/Los_Angeles"))
        )

        #expect(titles(list) == [.thisWeek: ["일요일", "다른 zone의 일요일"], .later: ["월요일"]])
    }

    @Test func onASundayTheWeekEndsTodaySoTheMondayAfterIsLater() throws {
        let items = [
            try task("일요일", due: date("2026-03-08")), try task("월요일", due: date("2026-03-09")),
            try task("다음 일요일", due: date("2026-03-15")),
        ]

        let list = try AgendaList.of(items, today: try CalendarDate(parsing: "2026-03-08"))

        #expect(titles(list) == [.today: ["일요일"], .later: ["월요일", "다음 일요일"]])
    }

    @Test func onAMondayTheWeekRunsToTheSundaySixDaysOn() throws {
        let items = [
            try task("어제 일요일", due: date("2026-03-08")), try task("화요일", due: date("2026-03-10")),
            try task("일요일", due: date("2026-03-15")), try task("다음 월요일", due: date("2026-03-16")),
        ]

        let list = try AgendaList.of(items, today: try CalendarDate(parsing: "2026-03-09"))

        #expect(titles(list) == [.past: ["어제 일요일"], .thisWeek: ["화요일", "일요일"], .later: ["다음 월요일"]])
    }

    @Test func anEntryOverDaysThatReachesTodayIsTodaysAndOneThatEndedBeforeTodayIsPast() throws {
        let list = try of(
            try item("축제", "event", starts: date("2026-03-02"), ends: date("2026-03-05")),
            try item("지난 행사", "event", starts: date("2026-03-01"), ends: date("2026-03-03"))
        )

        #expect(titles(list) == [.past: ["지난 행사"], .today: ["축제"]])
    }

    @Test func theWindowIsTodayMinus14DaysToTodayPlus27() throws {
        let list = try of(
            try task("창 앞", due: date("2026-02-17")), try task("창 첫날", due: date("2026-02-18")),
            try task("창 끝날", due: date("2026-03-31")), try task("창 뒤", due: date("2026-04-01"))
        )

        #expect(titles(list) == [.past: ["창 첫날"], .later: ["창 끝날"]])
    }

    @Test func anItemWithNoDateShowsUnderNoDateOnlyForAKindWithProgressAndNotWhenDone() throws {
        let list = try of(
            try task("날짜 없는 할 일"), try task("끝낸 할 일", progress: "completed"),
            try item("과제", "assignment", fields: #"{"course_id":"\#(Self.course)"}"#),
            try item("기회", "opportunity", fields: #"{"progress":"cancelled"}"#),
            try item("메모", "note"), try item("행사", "event")
        )

        #expect(titles(list) == [.undated: ["과제", "날짜 없는 할 일"]])
        #expect(list.rows.map(\.progress) == [nil, .planned])
    }

    @Test func aDoneItemShowsCheckedFromTodayOnAndNotAmongThePast() throws {
        let list = try of(
            try task("지난 완료", progress: "completed", due: date("2026-03-03")),
            try task("오늘 완료", progress: "completed", due: date("2026-03-04")),
            try task("취소", progress: "cancelled", due: date("2026-03-20")),
            try task("지난 미완료", due: date("2026-03-03"))
        )

        #expect(titles(list) == [.past: ["지난 미완료"], .today: ["오늘 완료"], .later: ["취소"]])
        let done = try #require(list.rows.first { $0.title == "오늘 완료" })
        #expect(done.checked && done.checkable)
        let cancelled = try #require(list.rows.first { $0.title == "취소" })
        #expect(cancelled.cancelled)
        #expect(!cancelled.checkable)
    }

    @Test func classesAndLectureSessionsAreNoRowsAndAKindWithoutProgressTakesNoCheck() throws {
        let list = try of(
            try item("강의", "lecture_session", fields: #"{"course_id":"\#(Self.course)","date":{"date":"2026-03-04","tz":"Asia/Seoul"}}"#),
            try item("자료구조", "course", fields: #"{"schedule_slots":[]}"#),
            try item("중간고사", "exam", due: #""2026-03-04T01:00:00.000Z""#, fields: #"{"course_id":"\#(Self.course)"}"#),
            try item("공지", "announcement", due: #""2026-03-04T02:00:00.000Z""#)
        )

        #expect(titles(list) == [.today: ["중간고사", "공지"]])
        #expect(list.rows.map(\.checkable) == [false, false])
    }

    @Test func aRowCarriesTheProgressShownAsItIsAndTheItemsPending() throws {
        let list = try of(
            try task("새 값", progress: "archived", due: date("2026-03-04")),
            try item("진행 없는 과제", "assignment", due: date("2026-03-04"), fields: #"{"course_id":"\#(Self.course)"}"#, pending: true)
        )

        let unknown = try #require(list.rows.first { $0.title == "새 값" })
        #expect(unknown.shownProgress == .string("archived"))
        #expect(unknown.progress == nil)
        #expect(unknown.checkable)
        #expect(!unknown.pending)
        let absent = try #require(list.rows.first { $0.title == "진행 없는 과제" })
        #expect(absent.shownProgress == .null)
        #expect(absent.pending)
    }

    @Test func anItemWhoseDatesTheAgendaCannotPlaceIsLeftOutAndTheRestOfTheListShows() throws {
        let list = try of(
            try item("깨진 강의", "lecture_session", fields: #"{"course_id":"\#(Self.course)","date":"어제"}"#),
            try item("끝이 앞선 행사", "event", starts: date("2026-03-05"), ends: date("2026-03-04")),
            try task("과제", due: date("2026-03-04"))
        )

        #expect(list.rows.map(\.title) == ["과제"])
    }

    @Test func anItemWithAStartAndADueTimeShowsOnceForEachAndACreateNotAnsweredYetShowsToo() throws {
        let unsent = UserData.ItemView(id: "0000ffff-0000-4000-8000-00000000ffff", kind: .task, row: [
            "id": .string("0000ffff-0000-4000-8000-00000000ffff"), "kind": .string("task"), "title": .string("보낸 적 없음"),
            "due_at": .string("2026-03-05T01:00:00.000Z"), "fields": .object(["progress": .string("planned")]),
        ], pending: true)
        let list = try of(
            try item(
                "발표", "task", starts: #""2026-03-04T01:00:00.000Z""#, due: #""2026-03-10T01:00:00.000Z""#, fields: #"{"progress":"planned"}"#
            ),
            unsent
        )

        #expect(list.rows.map(\.title) == ["발표", "보낸 적 없음", "발표"])
        #expect(list.rows.map(\.role) == [.happens, .due, .due])
        #expect(Set(list.rows.map(\.id)).count == 3)
    }

    @Test func theRemindersOfAnItemShowInTimeOrderWithThoseAfterItsDueTimeAndWhetherOneDoesNotRead() throws {
        let view = try item("과제", "task", due: #""2026-03-05T01:00:00.000Z""#, fields: """
            {"reminders":["2026-03-05T02:00:00.000Z","2026-03-04T01:00:00.000Z","soon"]}
            """)

        let reminders = ItemReminders(try #require(view.item))

        #expect(reminders.shown.map(\.text) == ["2026-03-04T01:00:00.000Z", "2026-03-05T02:00:00.000Z"])
        #expect(reminders.late.map(\.text) == ["2026-03-05T02:00:00.000Z"])
        #expect(reminders.unread)
        #expect(ItemReminders(try #require(try task("없음").item)) == ItemReminders(try #require(try item("없음", "note").item)))
        // No list at all is not "none": an edit would write over what the Hub holds there.
        let other = ItemReminders(try #require(try item("과제", "task", fields: #"{"reminders":{"at":"2026-03-05T02:00:00.000Z"}}"#).item))
        #expect(other.unread)
        #expect(other.shown.isEmpty)
    }

    // MARK: -

    private func of(_ items: UserData.ItemView...) throws -> AgendaList {
        try AgendaList.of(items, today: wednesday)
    }

    private func titles(_ list: AgendaList) -> [AgendaList.Bucket: [String]] {
        list.buckets.mapValues { $0.map(\.title) }
    }

    private func task(_ title: String, progress: String = "planned", due: String? = nil) throws -> UserData.ItemView {
        try item(title, "task", due: due, fields: #"{"progress":"\#(progress)"}"#)
    }

    private func item(
        _ title: String, _ kind: String, starts: String? = nil, due: String? = nil, ends: String? = nil, fields: String = "{}",
        pending: Bool = false
    ) throws -> UserData.ItemView {
        made += 1
        let id = String(format: "%08x-0000-4000-8000-%012x", made, made)
        let dates = [("starts_at", starts), ("due_at", due), ("ends_at", ends)].compactMap { key, value in value.map { (key, $0) } }
        var columns = dates.map { #","\#($0.0)":\#($0.1)"# }.joined()
        if dates.contains(where: { $0.1.hasPrefix("{") }) { columns += #","all_day":true"# }
        let row = try WireJSON.decode([String: JSONValue].self, from: Data(
            #"{"id":"\#(id)","kind":"\#(kind)","schema_version":1,"title":"\#(title)","fields":\#(fields),"rev":\#(made)\#(columns)}"#.utf8
        ))
        return UserData.ItemView(id: id, kind: ItemKind(rawValue: kind), row: row, pending: pending)
    }

    private func date(_ day: String, _ tz: String = "Asia/Seoul") -> String {
        #"{"date":"\#(day)","tz":"\#(tz)"}"#
    }
}
