import CampusLifeKit
import Foundation
import Wire

/// "강의" as the screens observe it (#16 PR8d decision 12): LectureModel's state on the main actor. The views take this
/// state and a jump closure only, so #15 can lay them out otherwise.
@MainActor
final class LecturesScreen: ObservableObject {
    @Published private(set) var courses: [Lectures.CourseSessions] = []
    @Published private(set) var forks: [String: Lectures.ForkOf] = [:]
    @Published private(set) var detail: Lectures.Detail?
    @Published private(set) var note: LectureModel.Reading?

    private let model: LectureModel

    init(model: LectureModel) {
        self.model = model
        model.changed = { [weak self] _ in
            Task { @MainActor in self?.take() }
        }
    }

    convenience init(link: DeviceLink, files: MaterialFiles) {
        self.init(model: LectureModel(
            rows: { try link.cached(Lectures.entities) }, files: files,
            run: { work in DispatchQueue.global(qos: .userInitiated).async(execute: work) }
        ))
    }

    /// Reads the sessions again, as after a pass.
    func reload() { model.reload() }

    /// Opens session with its current note, or with note, one of its earlier ones.
    func open(session: String, note: String? = nil) { model.open(session: session, note: note) }

    func close() { model.close() }

    /// Takes the model's state as it is now, not the one a change sent: a later change may have come first.
    private func take() {
        let now = model.state
        courses = now.courses
        forks = now.forks
        detail = now.detail
        note = now.note
    }
}
