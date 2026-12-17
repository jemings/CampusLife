import Foundation
import Wire

/// The courses shown, and a course's lecture session on a day (Android's campus/Campus.kt, D10).
public struct Campus: Sendable {
    public struct Course: Sendable, Hashable, Identifiable {
        public let id: String
        public let title: String
        /// What a file of the course goes out with: its default_cloud_policy, else local only.
        public let cloudPolicy: CloudPolicy
    }

    private let data: UserData

    public init(data: UserData) {
        self.data = data
    }

    /// The courses shown, by title.
    public func courses() throws -> [Course] {
        try data.items().filter { $0.kind == .course }.map(Self.made).sorted { ($0.title, $0.id) < ($1.title, $1.id) }
    }

    /// The course shown as id; refused when none is.
    public func course(_ id: String) throws -> Course {
        guard let item = try data.items().first(where: { $0.id == id && $0.kind == .course }) else {
            throw StoreError.refused("course \(id) is not shown")
        }
        return Self.made(item)
    }

    /// The LectureSession of the course on day: the one shown for that date, or a new one, found or made in one
    /// transaction (D10).
    public func sessionFor(courseID: String, day: LocalDay) throws -> String {
        guard TimeZone(identifier: day.tz) != nil else { throw StoreError.refused("no zone \(day.tz)") }
        let shown = try course(courseID)
        let date = day.date.text
        let fields: [String: JSONValue] = [
            "course_id": .string(courseID), "date": .object(["date": .string(date), "tz": .string(day.tz)]),
        ]
        let session = ItemData(kind: .lectureSession, title: "\(shown.title) \(date)", fields: fields)
        return try data.findOrCreate(session) { shown in
            guard shown.kind == .lectureSession, shown.fields["course_id"] == .string(courseID),
                  case .object(let local)? = shown.fields["date"] else { return false }
            return local["date"] == .string(date)
        }
    }

    private static func made(_ item: UserData.ItemView) -> Course {
        Course(id: item.id, title: item.title ?? "", cloudPolicy: Shares.cloudPolicy(of: item.fields))
    }
}
