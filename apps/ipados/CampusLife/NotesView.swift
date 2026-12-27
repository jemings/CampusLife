import CampusLifeKit
import SwiftUI
import Wire

/// "노트": the user's notes, newest first, a new one, and an editor that saves only when told to (#16 PR8 decision 6).
struct NotesView: View {
    enum Editing: Identifiable {
        case new
        case note(Notes.Note)

        var id: String {
            switch self {
            case .new: ""
            case .note(let note): note.id
            }
        }
    }

    @ObservedObject var screen: NotesScreen
    @ObservedObject var conflicts: ConflictsScreen
    /// The note another screen asked to open.
    @Binding var focus: String?
    /// The notes forked from a lecture note, by note id.
    let forks: [String: Lectures.ForkOf]
    let toConflict: (String) -> Void
    let jump: (Locator) -> Void
    let toLecture: (String) -> Void
    @State private var editing: Editing?

    var body: some View {
        List {
            if screen.notes.isEmpty {
                Text("노트가 아직 없습니다.")
                    .foregroundStyle(.secondary)
            }
            ForEach(screen.notes) { note in
                Button {
                    editing = .note(note)
                } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(note.title)
                        if let body = note.body, !body.isEmpty {
                            Text(body).lineLimit(2).font(.caption).foregroundStyle(.secondary)
                        }
                        if note.pending {
                            Text("보내는 중").font(.caption).foregroundStyle(.orange)
                        }
                    }
                }
            }
        }
        .navigationTitle("노트")
        .toolbar {
            Button("새 노트") { editing = .new }
        }
        .sheet(item: $editing) { editing in
            switch editing {
            case .new:
                NewNoteSheet(screen: screen, close: { self.editing = nil })
            case .note(let note):
                NoteEditorSheet(
                    screen: screen, note: note, conflicted: conflicts.open(for: note.id).first?.id, forkOf: forks[note.id]
                ) { exit in
                    self.editing = nil
                    switch exit {
                    case .close: break
                    case .conflict(let id): toConflict(id)
                    case .evidence(let locator): jump(locator)
                    case .lecture(let session): toLecture(session)
                    }
                }
            }
        }
        .onAppear {
            screen.reload()
            take()
        }
        .onChange(of: focus) { take() }
        .onChange(of: screen.notes) { take() }
    }

    private func take() {
        guard let id = focus, let note = screen.notes.first(where: { $0.id == id }) else { return }
        focus = nil
        editing = .note(note)
    }
}

/// A new note: a title and a body, sent as one create.
struct NewNoteSheet: View {
    @ObservedObject var screen: NotesScreen
    let close: () -> Void
    @State private var new = NewNote()
    @State private var asking = false

    private var changed: Bool { !new.title.isEmpty || !new.body.isEmpty }

    var body: some View {
        NavigationStack {
            Form {
                Section("제목") {
                    TextField("제목", text: $new.title)
                        .accessibilityIdentifier("note.title")
                }
                Section("본문") {
                    TextEditor(text: $new.body)
                        .frame(minHeight: 280)
                        .accessibilityIdentifier("note.body")
                }
            }
            .keepsText(changed)
            .navigationTitle("새 노트")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("닫기") { if changed { asking = true } else { close() } }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("저장") { screen.create(new) { made in if made { close() } } }
                        .disabled(new.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
            .confirmationDialog("저장하지 않은 내용을 버릴까요?", isPresented: $asking, titleVisibility: .visible) {
                Button("저장 안 함", role: .destructive, action: close)
                Button("취소", role: .cancel) {}
            }
            .interactiveDismissDisabled(changed)
        }
    }
}

/// A note open for editing: its title and body as they were when it opened are what the save compares against, so a
/// change another device made since is kept as a conflict, not overwritten. Its evidence is shown, never edited.
struct NoteEditorSheet: View {
    @ObservedObject var screen: NotesScreen
    let note: Notes.Note
    /// The open record of this note, if any: the editor says so and still edits.
    let conflicted: String?
    /// The lecture note this one was forked from, when it was (#16 PR8d decision 11).
    let forkOf: Lectures.ForkOf?
    /// Leaves the editor without asking: after a save, or once the editor asked.
    let leave: (NoteEditor.Exit) -> Void
    @StateObject private var editor: NoteEditor
    /// The moves to another Hub there had been when it opened.
    @State private var moves: Int

    init(
        screen: NotesScreen, note: Notes.Note, conflicted: String?, forkOf: Lectures.ForkOf? = nil,
        leave: @escaping (NoteEditor.Exit) -> Void
    ) {
        self.screen = screen
        self.note = note
        self.conflicted = conflicted
        self.forkOf = forkOf
        self.leave = leave
        _editor = StateObject(wrappedValue: NoteEditor(note: note, leave: leave))
        _moves = State(initialValue: screen.moves)
    }

    var body: some View {
        NavigationStack {
            form
                .keepsText(editor.draft.isChanged)
                .navigationTitle(note.title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("닫기") { editor.request(.close) }
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("저장") { screen.save(editor.draft) { saved in if saved { leave(.close) } } }
                            .disabled(!editor.draft.canSave)
                    }
                }
                .confirmationDialog(
                    "저장하지 않은 내용을 버릴까요?", isPresented: asked, titleVisibility: .visible, presenting: editor.asking
                ) { exit in
                    Button("저장 안 함", role: .destructive) { editor.discard(exit) }
                    Button("취소", role: .cancel) { editor.keepEditing() }
                }
                .interactiveDismissDisabled(editor.draft.isChanged)
        }
    }

    private var form: some View {
        Form {
            if let conflicted {
                Section {
                    Button("이 노트에 열린 충돌이 있습니다. 눌러서 비교하세요.") { editor.request(.conflict(conflicted)) }
                }
            }
            if let forkOf {
                Section {
                    if forkOf.newer {
                        Text("새 버전 있음: 이 노트를 가져온 AI 노트보다 새 노트가 있습니다.")
                            .accessibilityIdentifier("note.newer")
                    }
                    Button("강의 상세 열기") { editor.request(.lecture(forkOf.session)) }
                        .accessibilityIdentifier("note.lecture")
                }
            }
            Section("제목") {
                TextField("제목", text: $editor.draft.title)
                    .accessibilityIdentifier("note.title")
            }
            Section("본문") {
                TextEditor(text: $editor.draft.body)
                    .frame(minHeight: 280)
                    .accessibilityIdentifier("note.body")
            }
            evidence
        }
    }

    @ViewBuilder private var evidence: some View {
        if screen.offersEvidence(of: note, since: moves) {
            Section("근거") {
                ForEach(Array(note.refs.enumerated()), id: \.offset) { _, ref in
                    ForEach(Array(ref.locators.enumerated()), id: \.offset) { index, locator in
                        evidenceButton(ref.key, locator)
                            .accessibilityIdentifier("note.evidence.\(ref.key).\(index)")
                    }
                }
            }
        }
    }

    private func evidenceButton(_ key: String, _ locator: Locator) -> some View {
        Button("[^\(key)] \(locator.text(.korean))") { editor.request(.evidence(locator)) }
            .disabled(locator.blob == nil && !Self.isRecording(locator))
    }

    private var asked: Binding<Bool> {
        Binding(get: { editor.asking != nil }, set: { if !$0 { editor.keepEditing() } })
    }

    private static func isRecording(_ locator: Locator) -> Bool {
        if case .mediaTime(.capture, _, _) = locator { return true }
        return false
    }
}
