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
        []
    }

    /// The LectureSession of the course on day: the one shown for that date, or a new one (D10).
    public func sessionFor(courseID: String, day: LocalDay) throws -> String {
        throw StoreError.refused("not yet")
    }
}
