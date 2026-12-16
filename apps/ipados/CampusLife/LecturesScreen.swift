import CampusLifeKit
import Foundation
import Wire

/// "강의" as the screens observe it (#16 PR8d decision 12): the sessions by course and the notes forked from lecture
/// notes, shared by every window; each 강의 상세 reads its own session through detailScreen() (orchestrator decision
/// 2026-12-16), so opening or leaving one in a window never changes another window's. The views take this state and a
/// jump closure only, so #15 can lay them out otherwise.
@MainActor
final class LecturesScreen: ObservableObject {
    @Published private(set) var courses: [Lectures.CourseSessions] = []
    @Published private(set) var forks: [String: Lectures.ForkOf] = [:]
    /// Counts the reloads, so each 강의 상세 open reads its session again after a pass.
    @Published private(set) var passes = 0

    private let model: LectureModel
    private let make: () -> LectureModel

    /// model reads the list; make gives each 강의 상세 a model of its own.
    init(model: LectureModel, make: @escaping () -> LectureModel) {
        self.model = model
        self.make = make
        model.changed = { [weak self] _ in
            Task { @MainActor in self?.take() }
        }
    }

    convenience init(link: DeviceLink, files: MaterialFiles) {
        let make = {
            LectureModel(
                rows: { try link.cached(Lectures.entities) }, files: files,
                run: { work in DispatchQueue.global(qos: .userInitiated).async(execute: work) }
            )
        }
        self.init(model: make(), make: make)
    }

    /// Reads the sessions again, as after a pass, and has every 강의 상세 open read its session again.
    func reload() {
        model.reload()
        passes += 1
    }

    /// A reading of one session for one 강의 상세, its own.
    func detailScreen() -> LectureDetailScreen {
        LectureDetailScreen(model: make())
    }

    /// Takes the model's state as it is now, not the one a change sent: a later change may have come first.
    private func take() {
        let now = model.state
        courses = now.courses
        forks = now.forks
    }
}

/// One 강의 상세 as a window shows it: its own reading of its session, so another window's never changes it.
@MainActor
final class LectureDetailScreen: ObservableObject {
    @Published private(set) var detail: Lectures.Detail?
    @Published private(set) var note: LectureModel.Reading?

    private let model: LectureModel

    init(model: LectureModel) {
        self.model = model
        model.changed = { [weak self] _ in
            Task { @MainActor in self?.take() }
        }
    }

    func open(session: String, note: String? = nil) { model.open(session: session, note: note) }

    func close() { model.close() }

    /// Reads the session open again, as after a pass.
    func reload() { model.reloadOpen() }

    private func take() {
        let now = model.state
        detail = now.detail
        note = now.note
    }
}
