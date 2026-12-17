import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Find-or-create and a course's session on a day (D10), case for case with Android's UserDataTest and CampusTest.
final class CampusTests {
    typealias F = StoreFixture

    let store: StoreFixture
    let campus: Campus
    let monday = LocalDay(date: CalendarDate(year: 2026, month: 3, day: 2)!, tz: "Asia/Seoul")
    var rev: Int64 = 0

    init() throws {
        store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        campus = Campus(data: store.items)
    }

    var items: UserData { store.items }

    @Test func findOrCreateFindsAnItemShownAPendingCreateAmongThemAndCreatesOnlyWhenNoneMatches() throws {
        let hubs = try pulled(kind: "course", title: "A")
        #expect(try items.findOrCreate(store.course("B")) { $0.title == "A" } == hubs)

        let created = try items.findOrCreate(store.course("B")) { $0.title == "B" }
        #expect(try items.findOrCreate(store.course("B")) { $0.title == "B" } == created)

        #expect(try creates().map(\.id) == [created])
        #expect(Set(try items.items().map(\.id)) == [hubs, created])
    }

    @Test func findOrCreatePassesOverADeletedItem() throws {
        let gone = try pulled(kind: "course", title: "A", deletedAt: "2026-03-01T00:00:00.000Z")
        let deleted = try items.create(store.course("A"))
        try items.delete(EntityRef(entity: .item, id: deleted))

        let found = try items.findOrCreate(store.course("A")) { $0.title == "A" }

        #expect(found != gone && found != deleted)
        #expect(try items.items().map(\.id) == [found])
    }

    @Test func findOrCreateStartsThePassesOnlyWhenItCreates() throws {
        let count = Box(0)
        let counted = UserData(db: store.db, wrote: { count.value += 1 })
        let hubs = try pulled(kind: "course", title: "A")

        #expect(try counted.findOrCreate(store.course("A")) { $0.title == "A" } == hubs)
        #expect(count.value == 0)
        _ = try counted.findOrCreate(store.course("B")) { $0.title == "B" }
        #expect(count.value == 1)
    }

    @Test func aCoursesSessionOnADayIsFoundAgainAndAnotherDayMakesAnother() throws {
        let course = try items.create(store.course("자료구조"))
        let tuesdayDay = LocalDay(date: CalendarDate(year: 2026, month: 3, day: 3)!, tz: "Asia/Seoul")

        let first = try campus.sessionFor(courseID: course, day: monday)
        #expect(try campus.sessionFor(courseID: course, day: monday) == first)
        let tuesday = try campus.sessionFor(courseID: course, day: tuesdayDay)

        #expect(first != tuesday)
        let made = try creates().dropFirst()
        #expect(made.map(\.id) == [first, tuesday])
        let session = try #require(made.first)
        #expect(session.data.kind == .lectureSession)
        #expect(session.data.title == "자료구조 2026-03-02")
        #expect(session.data.fields == [
            "course_id": .string(course), "date": .object(["date": .string("2026-03-02"), "tz": .string("Asia/Seoul")]),
        ])
    }

    @Test func aSessionTheHubSentIsFoundAndOneOfAnotherCourseIsNot() throws {
        let course = try pulled(kind: "course", title: "자료구조")
        let other = try pulled(kind: "course", title: "운영체제")
        let hubs = try pulled(kind: "lecture_session", title: "자료구조 3/2", fields: [
            "course_id": .string(course), "date": .object(["date": .string("2026-03-02"), "tz": .string("Asia/Seoul")]),
        ])

        #expect(try campus.sessionFor(courseID: course, day: monday) == hubs)
        #expect(try campus.sessionFor(courseID: other, day: monday) != hubs)
        #expect(try creates().count == 1)
    }

    @Test func aSessionOnADayTheContractRefusesIsRefused() throws {
        let course = try items.create(store.course("자료구조"))
        let queued = try creates().count

        #expect(throws: StoreError.self) {
            try self.campus.sessionFor(courseID: course, day: LocalDay(date: self.monday.date, tz: "Mars/Base"))
        }
        #expect(try creates().count == queued)
    }

    @Test func aSessionNeedsACourseThatIsShown() throws {
        let term = try items.create(ItemData(kind: .term, title: "1학기", fields: [:]))

        for id in [term, UUID().uuidString.lowercased()] {
            #expect(throws: StoreError.self) { try self.campus.sessionFor(courseID: id, day: self.monday) }
        }
    }

    @Test func theCoursesShownAreListedByTitleWithTheirPolicy() throws {
        _ = try items.create(store.course("운영체제"))
        let open = try pulled(kind: "course", title: "공개 강의", fields: ["default_cloud_policy": .string("cloud_allowed")])
        _ = try items.create(ItemData(kind: .term, title: "1학기", fields: [:]))

        let courses = try campus.courses()
        #expect(courses.map(\.title) == ["공개 강의", "운영체제"])
        #expect(courses.first?.id == open)
        #expect(courses.map(\.cloudPolicy) == [.cloudAllowed, .localOnly])
    }

    private func creates() throws -> [CreateItem] {
        try store.sync.nextBatch().compactMap { row in
            guard case .createItem(let create) = try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) else { return nil }
            return create
        }
    }

    /// An Item the Hub sent in a pull.
    private func pulled(
        kind: String, title: String, fields: [String: JSONValue] = [:], deletedAt: String? = nil
    ) throws -> String {
        let id = UUID().uuidString.lowercased()
        rev += 1
        var row: [String: JSONValue] = [
            "id": .string(id), "kind": .string(kind), "schema_version": .integer(1), "title": .string(title),
            "fields": .object(fields), "rev": .integer(rev),
        ]
        if let deletedAt { row["deleted_at"] = .string(deletedAt) }
        try store.sync.beginPull()
        try store.sync.applyPage(ChangesPage(
            hubID: F.hubID, epoch: F.epoch, changes: [Change(entity: .item, id: id, rev: rev, deleted: false, data: row)],
            nextSince: rev, hasMore: false
        ))
        return id
    }
}
