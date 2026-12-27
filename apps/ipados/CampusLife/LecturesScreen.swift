import CampusLifeKit
import Foundation
import Wire

/// "강의" as the screens observe it (#16 PR8d decision 12): the sessions by course and the notes forked from lecture
/// notes, shared by every window; each 강의 상세 reads its own session through detailScreen() (orchestrator decision
/// 2026-12-16), so opening or leaving one in a window never changes another window's. A pass reaches every 강의 상세
/// from here, not through a view (re-review row 1). The views take this state and a jump closure only, so #178 can lay
/// them out otherwise.
@MainActor
final class LecturesScreen: ObservableObject {
    @Published private(set) var courses: [Lectures.CourseSessions] = []
    @Published private(set) var forks: [String: Lectures.ForkOf] = [:]

    private let model: LectureModel
    private let make: () -> LectureModel
    /// The 강의 상세 screens made here, kept weakly: a window that goes takes its own with it.
    private var details: [Weak] = []

    private struct Weak {
        weak var screen: LectureDetailScreen?
    }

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
                rows: { try link.shelfRows() }, files: files,
                run: { work in DispatchQueue.global(qos: .userInitiated).async(execute: work) }
            )
        }
        self.init(model: make(), make: make)
    }

    /// Reads the sessions again, as after a pass, and has every 강의 상세 open read its session again.
    func reload() {
        model.reload()
        details.removeAll { $0.screen == nil }
        for each in details { each.screen?.reload() }
    }

    /// Nothing of the Hub before is offered any more, in the list and in every 강의 상세.
    func hubMoved() {
        model.hubMoved()
        for each in details { each.screen?.hubMoved() }
    }

    /// A reading of one session for one 강의 상세, its own; each pass reaches it until it goes.
    func detailScreen() -> LectureDetailScreen {
        let screen = LectureDetailScreen(model: make())
        details.removeAll { $0.screen == nil }
        details.append(Weak(screen: screen))
        return screen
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

    func hubMoved() { model.hubMoved() }

    private func take() {
        let now = model.state
        detail = now.detail
        note = now.note
    }
}
